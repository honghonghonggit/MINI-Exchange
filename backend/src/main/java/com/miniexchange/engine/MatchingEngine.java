package com.miniexchange.engine;

import com.miniexchange.journal.Journal;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * 단일 매칭 스레드 + 명령 큐 + 저널.
 *
 * 설계 결정:
 *   - 코어는 매칭 스레드 하나만 만진다 → 락 없이 race condition을 없앤다.
 *   - 큐에 쌓인 명령을 묶어서 "저널에 기록 → fsync → 처리 → 응답" 순으로 진행한다.
 *     응답이 나갔다면 그 명령은 디스크에 있다. 묶음은 바쁠수록 커져 fsync 비용이 나뉜다.
 *   - 받을 수 없으면 줄을 세우지 않고 바로 거절한다. 큐가 찼거나 DB 반영이 한계 이상 밀렸을 때다.
 *   - 저널 쓰기 실패나 코어의 예외 뒤에는 상태를 믿을 수 없으므로 멈추고, 이후 요청을 모두 거절한다(fail-stop).
 *     살아 있는 척하며 접수만 받는 상태를 만들지 않는 것이 핵심이다.
 */
@Slf4j
public class MatchingEngine {

    /**
     * @param queueCapacity  처리를 기다릴 수 있는 명령 수
     * @param maxLag         DB 반영이 이만큼 밀리면 새 명령을 거절
     * @param segmentRecords 저널 조각 하나에 담을 명령 수
     * @param keepSegments   DB 반영이 끝난 뒤에도 리플레이용으로 남길 조각 수
     */
    public record Limits(int queueCapacity, long maxLag, long segmentRecords, int keepSegments) {
        public static Limits defaults() { return new Limits(10_000, 50_000, 50_000, 3); }
    }

    /** DB 반영이 어디까지 됐는지. 엔진이 반영 방식을 알 필요가 없도록 숫자만 받는다. */
    public record Downstream(Consumer<Outcome> sink, LongSupplier lag, LongSupplier projectedSeq) {}

    /** command와 query 중 하나만 채운다. */
    private record Pending(Command command, Function<ExchangeCore, ?> query, CompletableFuture<Object> result) {}

    private static final int MAX_BATCH = 1_024;
    private static final long IDLE_POLL_MS = 20;
    private static final long SNAPSHOT_INTERVAL_MS = 50;
    private static final long AUDIT_INTERVAL_MS = 10_000;

    private final ExchangeCore core;
    private final Journal journal;
    private final Downstream downstream;
    private final Limits limits;
    private final ArrayBlockingQueue<Pending> queue;
    private final Thread thread = new Thread(this::run, "matching-thread");

    private volatile boolean accepting = true;
    private volatile boolean stopping;
    private volatile boolean dead;     // 매칭 스레드가 끝나 큐를 꺼낼 사람이 없음
    private volatile String stopReason;

    // 다른 스레드가 읽는 값: 매칭 스레드가 불변 객체나 숫자로만 내보낸다.
    private volatile OrderBookSnapshot lastSnapshot;
    private volatile long lastTradePrice;
    private volatile int openOrderCount;
    private volatile long lastAuditAt;

    private boolean bookDirty;
    private long lastSnapshotAt;

    private volatile long lastLatencyNs;
    private final LongAdder totalLatencyNs = new LongAdder();
    private final LongAdder commandCount = new LongAdder();
    private final LongAdder overloadedCount = new LongAdder();
    private final LongAdder tradesInWindow = new LongAdder();
    private volatile long windowStartMs = System.currentTimeMillis();
    private volatile double lastTps;

    /** core는 이 시점부터 매칭 스레드의 것이다. 호출한 쪽은 더 이상 만지지 않는다. */
    public MatchingEngine(ExchangeCore core, Journal journal, Downstream downstream, Limits limits) {
        this.core = core;
        this.journal = journal;
        this.downstream = downstream;
        this.limits = limits;
        this.queue = new ArrayBlockingQueue<>(limits.queueCapacity());
        this.lastSnapshot = core.bookSnapshot();
        this.lastTradePrice = core.lastTradePrice();
        this.openOrderCount = core.openOrderCount();
        this.thread.setDaemon(true);
    }

    public void start() { thread.start(); }

    // --- 입력 (아무 스레드) ---

    /**
     * 명령을 접수한다. 돌려준 future는 명령이 디스크에 기록되고 처리까지 끝난 뒤 완료된다.
     * @throws EngineUnavailableException 접수하지 못함(처리되지 않은 것이 확실함)
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public CompletableFuture<Outcome> submit(Command command) {
        checkAccepting();
        long lag = downstream.lag().getAsLong();
        if (lag > limits.maxLag()) {
            overloadedCount.increment();
            throw EngineUnavailableException.overloaded("DB 반영이 " + lag + "건 밀림");
        }
        CompletableFuture result = new CompletableFuture<>();
        enqueue(new Pending(command, null, result));
        return result;
    }

    /** 매칭 스레드에서 코어를 읽는다. 앞서 접수된 명령이 모두 반영된 값을 본다. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public <T> CompletableFuture<T> query(Function<ExchangeCore, T> reader) {
        checkAccepting();
        CompletableFuture result = new CompletableFuture<>();
        enqueue(new Pending(null, reader, result));
        return result;
    }

    private void checkAccepting() {
        if (!accepting) throw EngineUnavailableException.stopped(stopReason);
    }

    private void enqueue(Pending p) {
        if (!queue.offer(p)) {
            overloadedCount.increment();
            throw EngineUnavailableException.overloaded("대기 줄이 가득 참");
        }
        // 넣는 사이에 엔진이 멈췄다면 아무도 꺼내지 않으므로 직접 정리한다.
        if (dead) failQueued();
    }

    // --- 매칭 스레드 ---

    private void run() {
        List<Pending> batch = new ArrayList<>(MAX_BATCH);
        List<Command> commands = new ArrayList<>(MAX_BATCH);
        try {
            while (true) {
                Pending first = queue.poll(IDLE_POLL_MS, TimeUnit.MILLISECONDS);
                if (first != null) {
                    batch.add(first);
                    queue.drainTo(batch, MAX_BATCH - 1);
                } else if (stopping) {
                    publishSnapshot(System.currentTimeMillis(), true);
                    dead = true;
                    failQueued();
                    return;
                }
                process(batch, commands);
                batch.clear();
                commands.clear();
            }
        } catch (InterruptedException e) {
            fail("매칭 스레드가 중단됨", e, batch);
        } catch (Throwable e) { // 어떤 이유로든 이 스레드가 죽으면 반드시 접수도 멈춘다
            fail(e.toString(), e, batch);
        }
    }

    private void process(List<Pending> batch, List<Command> commands) throws IOException {
        // 시계가 뒤로 가도 저널의 시각은 뒤로 가지 않게 한다.
        long now = Math.max(System.currentTimeMillis(), core.ts());
        long seq = core.seq();

        Command release = core.viReleaseDue(now) ? Command.viRelease().at(++seq, now) : null;
        if (release != null) journal.append(release);
        for (Pending p : batch) {
            Command c = p.command() == null ? null : p.command().at(++seq, now);
            if (c != null) journal.append(c);
            commands.add(c);
        }
        if (seq > core.seq()) journal.sync();

        if (release != null) apply(release);
        for (int i = 0; i < batch.size(); i++) {
            Pending p = batch.get(i);
            p.result().complete(p.query() != null ? p.query().apply(core) : apply(commands.get(i)));
        }

        openOrderCount = core.openOrderCount();
        publishSnapshot(now, false);
        audit(now);
        if (journal.recordsInSegment() >= limits.segmentRecords()) {
            journal.startSegment(core.state());
            journal.prune(downstream.projectedSeq().getAsLong(), limits.keepSegments());
        }
    }

    private Outcome apply(Command c) {
        long start = System.nanoTime();
        Outcome outcome = core.apply(c);
        long elapsed = System.nanoTime() - start;
        lastLatencyNs = elapsed;
        totalLatencyNs.add(elapsed);
        commandCount.increment();

        bookDirty = true;
        if (!outcome.trades().isEmpty()) {
            tradesInWindow.add(outcome.trades().size());
            lastTradePrice = core.lastTradePrice();
        }
        downstream.sink().accept(outcome);
        return outcome;
    }

    /** 호가 스냅샷은 호가창 전체를 훑으므로 주문마다가 아니라 일정 간격으로만 만든다. */
    private void publishSnapshot(long now, boolean force) {
        if (!bookDirty || (!force && now - lastSnapshotAt < SNAPSHOT_INTERVAL_MS)) return;
        lastSnapshot = core.bookSnapshot();
        lastSnapshotAt = now;
        bookDirty = false;
    }

    private void audit(long now) {
        if (now - lastAuditAt < AUDIT_INTERVAL_MS) return;
        List<String> problems = core.audit();
        if (!problems.isEmpty()) throw new IllegalStateException("잔고 검사 실패: " + problems);
        lastAuditAt = now;
    }

    private void fail(String why, Throwable cause, List<Pending> inFlight) {
        log.error("매칭 엔진 정지, 이후 주문을 모두 거절: {}", why, cause);
        halt(why);
        dead = true;
        // 이미 저널에 쓰였을 수도 있어 처리 여부를 단정할 수 없다. 이미 완료된 응답에는 영향이 없다.
        IllegalStateException unknown = new IllegalStateException("처리 여부를 확인할 수 없음: " + why);
        for (Pending p : inFlight) p.result().completeExceptionally(unknown);
        failQueued();
    }

    private void failQueued() {
        Pending p;
        while ((p = queue.poll()) != null) {
            p.result().completeExceptionally(EngineUnavailableException.stopped(stopReason));
        }
    }

    // --- 정지 ---

    /** 외부 사정(다른 서버가 DB를 이어받음 등)으로 접수를 영구히 멈춘다. */
    public void halt(String why) {
        stopReason = why;
        accepting = false;
    }

    /** 새 접수를 막고, 이미 접수한 명령은 모두 처리한 뒤 멈춘다. */
    public void stop() throws InterruptedException {
        halt("종료 중");
        stopping = true;
        thread.join(10_000);
    }

    // --- 조회 (아무 스레드) ---

    public OrderBookSnapshot snapshot() { return lastSnapshot; }
    /** 마지막 체결가 (0 = 아직 체결 없음). 시뮬레이터 트레이더가 시장을 읽는 데 사용. */
    public long lastTradePrice()        { return lastTradePrice; }
    public int openOrderCount()         { return openOrderCount; }
    public boolean accepting()          { return accepting; }
    public String stopReason()          { return stopReason; }
    public int queueDepth()             { return queue.size(); }
    public long overloadedCount()       { return overloadedCount.sum(); }
    public long processedCommandCount() { return commandCount.sum(); }
    /** 잔고 검사를 마지막으로 통과한 시각(epoch ms). 검사에 실패하면 엔진이 멈춘다. */
    public long lastAuditAt()           { return lastAuditAt; }

    /** 마지막 명령 처리 레이턴시 (µs). 저널 기록과 대기 시간은 빠져 있다. */
    public double lastLatencyUs() { return lastLatencyNs / 1_000.0; }

    /** 누적 평균 레이턴시 (µs) */
    public double avgLatencyUs() {
        long count = commandCount.sum();
        return count == 0 ? 0.0 : totalLatencyNs.sum() / 1_000.0 / count;
    }

    /** 최근 1초 체결 TPS */
    public synchronized double tps() {
        long now = System.currentTimeMillis();
        long elapsed = now - windowStartMs;
        if (elapsed >= 1_000) {
            lastTps = tradesInWindow.sumThenReset() * 1_000.0 / elapsed;
            windowStartMs = now;
        }
        return lastTps;
    }
}
