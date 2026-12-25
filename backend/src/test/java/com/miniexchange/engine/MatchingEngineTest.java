package com.miniexchange.engine;

import com.miniexchange.journal.Journal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static com.miniexchange.engine.Commands.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class MatchingEngineTest {

    @TempDir Path dir;
    private MatchingEngine engine;
    private Journal journal;
    private final AtomicLong lag = new AtomicLong();

    private MatchingEngine start(Journal j, Consumer<Outcome> sink, int queueCapacity) throws IOException {
        journal = j;
        journal.startSegment(CoreState.empty());
        engine = new MatchingEngine(new ExchangeCore(CoreState.empty(), new VolatilityGuard(0.02, 300, 1_000_000)),
                journal, new MatchingEngine.Downstream(sink, lag::get, () -> 0),
                new MatchingEngine.Limits(queueCapacity, 100, 1_000, 2));
        engine.start();
        return engine;
    }

    @AfterEach
    void tearDown() throws Exception {
        engine.stop();
        journal.close();
    }

    private Outcome run(Command c) throws Exception { return engine.submit(c).get(2, SECONDS); }

    @Test
    void 응답이_왔으면_그_명령은_이미_저널에_있다() throws Exception {
        List<String> order = new CopyOnWriteArrayList<>();
        start(new Journal(dir) {
            @Override public void sync() throws IOException { super.sync(); order.add("sync"); }
        }, o -> order.add("apply"), 100);

        run(Command.openAccount("a", 1_000_000, 100));
        assertThat(order).containsExactly("sync", "apply");
        List<Command> written = new ArrayList<>();
        Journal.read(journal.segments().get(0), written::add);
        assertThat(written).hasSize(1);
    }

    @Test
    void 여러_스레드가_동시에_주문해도_잔고가_맞는다() throws Exception {
        start(new Journal(dir), o -> {}, 20_000);
        for (int i = 0; i < 8; i++) run(Command.openAccount("a" + i, 5_000_000, 100));
        ExecutorService pool = Executors.newFixedThreadPool(8);
        for (int t = 0; t < 8; t++) {
            List<Command> mine = Commands.random(t, 2_000).subList(8, 2_000);
            pool.submit(() -> { for (Command c : mine) engine.submit(c); });
        }
        pool.shutdown();
        assertThat(pool.awaitTermination(20, SECONDS)).isTrue();
        assertThat(engine.query(ExchangeCore::audit).get(5, SECONDS)).isEmpty();
        assertThat(engine.query(ExchangeCore::seq).get(5, SECONDS)).isGreaterThanOrEqualTo(8 + 8 * 1_992);
        assertThat(journal.segments().size()).isGreaterThan(1); // 조각이 넘어가는 동안에도 문제없음
    }

    @Test
    void VI는_새_주문이_없어도_시간이_되면_해제된다() throws Exception {
        List<ViState> states = new CopyOnWriteArrayList<>();
        start(new Journal(dir), o -> { if (o.vi() != null) states.add(o.vi()); }, 100);
        run(Command.openAccount("a", 100_000_000, 100));
        run(sell(1, 50_000, 1));
        run(buy(1, 50_000, 1));
        run(sell(1, 53_000, 1));
        run(buy(1, 53_000, 1));
        assertThat(states).extracting(ViState::halted).containsExactly(true);
        await().atMost(2, SECONDS).until(() -> states.size() == 2);
        assertThat(states.get(1).halted()).isFalse();
    }

    @Test
    void 줄이_차거나_DB가_밀리면_바로_거절하고_풀리면_다시_받는다() throws Exception {
        CountDownLatch blocked = new CountDownLatch(1), release = new CountDownLatch(1);
        start(new Journal(dir), o -> {
            blocked.countDown();
            try { release.await(); } catch (InterruptedException ignored) { }
        }, 2);
        Future<Outcome> first = engine.submit(Command.openAccount("a", 0, 0));
        blocked.await();
        engine.submit(Command.openAccount("b", 0, 0));
        engine.submit(Command.openAccount("c", 0, 0));
        assertThatThrownBy(() -> engine.submit(Command.openAccount("d", 0, 0)))
                .isInstanceOfSatisfying(EngineUnavailableException.class, e -> assertThat(e.overloaded()).isTrue());
        release.countDown();
        first.get(2, SECONDS);
        await().atMost(2, SECONDS).until(() -> engine.queueDepth() == 0);

        lag.set(101);
        assertThatThrownBy(() -> engine.submit(Command.openAccount("d", 0, 0))).isInstanceOf(EngineUnavailableException.class);
        assertThat(engine.overloadedCount()).isEqualTo(2);
        lag.set(0);
        assertThat(run(Command.openAccount("d", 0, 0)).rejected()).isFalse();
        assertThat(engine.accepting()).isTrue();
    }

    @Test
    void 저널에_못_쓰면_성공이라고_답하지_않고_접수를_멈춘다() throws Exception {
        start(new Journal(dir) {
            @Override public void sync() throws IOException { throw new IOException("디스크 오류"); }
        }, o -> {}, 100);
        assertStopsWith("디스크 오류");
    }

    /** 고치기 전에는 DB 저장 큐가 차면 매칭 스레드만 조용히 죽고 접수는 계속 201을 돌려줬다. */
    @Test
    void 뒷단에서_예외가_나도_죽은_채로_접수를_계속하지_않는다() throws Exception {
        start(new Journal(dir), o -> { throw new RejectedExecutionException("저장 큐가 참"); }, 100);
        assertStopsWith("저장 큐가 참");
    }

    private void assertStopsWith(String reason) {
        Future<Outcome> ack = engine.submit(Command.openAccount("a", 0, 0));
        assertThatThrownBy(() -> ack.get(2, SECONDS)).isInstanceOf(ExecutionException.class);
        assertThat(engine.accepting()).isFalse();
        assertThat(engine.stopReason()).contains(reason);
        assertThatThrownBy(() -> engine.submit(Command.openAccount("b", 0, 0)))
                .isInstanceOfSatisfying(EngineUnavailableException.class, e -> assertThat(e.overloaded()).isFalse());
    }

    @Test
    void 정상_종료는_접수한_명령을_모두_처리한다() throws Exception {
        start(new Journal(dir), o -> {}, 10_000);
        List<Future<Outcome>> acks = new ArrayList<>();
        for (int i = 0; i < 5_000; i++) acks.add(engine.submit(Command.openAccount("a" + i, 0, 0)));
        engine.stop();
        assertThat(acks).allMatch(Future::isDone);
        assertThat(acks.get(4_999).get().rejected()).isFalse();
    }
}
