package com.miniexchange.projection;

import com.miniexchange.engine.Outcome;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 처리 결과를 모아 DB에 반영하는 스레드.
 *
 * 설계 결정:
 *   - 매칭 스레드는 큐에 넣기만 하므로 DB가 느리거나 끊겨도 멈추지 않는다.
 *     원본은 저널에 있어 이 큐를 잃어도 재시작하면 다시 만들어진다.
 *   - DB가 바쁠수록 한 묶음이 커져 주문당 비용이 줄어든다.
 *   - 실패하면 같은 묶음을 될 때까지 다시 시도한다. 밀린 양은 lag()로 드러나고,
 *     한계를 넘으면 엔진이 새 주문을 거절한다.
 */
@Slf4j
public class Projector {

    private static final int MAX_BATCH = 2_000;
    private static final long RETRY_MS = 1_000;

    private final ProjectionStore store;
    private final long epoch;
    private final Consumer<String> onFenced;
    private final LinkedBlockingQueue<Outcome> queue = new LinkedBlockingQueue<>();
    private final Thread thread = new Thread(this::run, "projector");

    private volatile long offeredSeq;
    private volatile long projectedSeq;
    private volatile boolean stopping;

    public Projector(ProjectionStore store, long epoch, long projectedSeq, Consumer<String> onFenced) {
        this.store = store;
        this.epoch = epoch;
        this.projectedSeq = projectedSeq;
        this.offeredSeq = projectedSeq;
        this.onFenced = onFenced;
        this.thread.setDaemon(true);
    }

    public void start() { thread.start(); }

    /** 매칭 스레드가 seq 순서대로 부른다. */
    public void offer(Outcome outcome) {
        offeredSeq = outcome.scalars().seq();
        queue.add(outcome);
    }

    /** 처리는 끝났지만 아직 DB에 없는 명령 수 */
    public long lag()          { return offeredSeq - projectedSeq; }
    public long projectedSeq() { return projectedSeq; }

    /** 남은 결과를 모두 반영하고 멈춘다. 제한 시간을 넘기면 포기하며, 남은 것은 다음 시작 때 저널로 복구된다. */
    public void stop(long timeoutMs) throws InterruptedException {
        stopping = true;
        thread.join(timeoutMs);
        if (thread.isAlive()) {
            log.warn("DB 반영을 끝내지 못하고 종료: {}건은 다음 시작 때 저널에서 복구", lag());
            thread.interrupt();
        }
    }

    private void run() {
        List<Outcome> batch = new ArrayList<>(MAX_BATCH);
        try {
            while (true) {
                Outcome first = queue.poll(100, TimeUnit.MILLISECONDS);
                if (first == null) {
                    if (stopping) return;
                    continue;
                }
                batch.add(first);
                queue.drainTo(batch, MAX_BATCH - 1);
                applyUntilDone(batch);
                projectedSeq = batch.get(batch.size() - 1).scalars().seq();
                batch.clear();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ProjectionStore.FencedException e) {
            log.error("DB 반영 중단: {}", e.getMessage());
            onFenced.accept(e.getMessage());
        }
    }

    private void applyUntilDone(List<Outcome> batch) throws InterruptedException {
        for (boolean retry = false; ; retry = true) {
            try {
                if (retry) store.evictFailedWriter(); // 앞 시도가 DB에 잠금을 남긴 채 끊겼을 수 있다
                store.apply(batch, epoch);
                return;
            } catch (ProjectionStore.FencedException e) {
                throw e;
            } catch (RuntimeException e) {
                log.error("DB 반영 실패, {}ms 뒤 재시도 (밀린 명령 {}건): {}", RETRY_MS, lag(), e.getMessage());
                Thread.sleep(RETRY_MS);
            }
        }
    }
}
