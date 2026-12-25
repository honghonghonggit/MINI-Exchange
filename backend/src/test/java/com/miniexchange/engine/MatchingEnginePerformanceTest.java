package com.miniexchange.engine;

import com.miniexchange.domain.Order;
import com.miniexchange.domain.OrderSide;
import com.miniexchange.domain.OrderStatus;
import com.miniexchange.domain.OrderType;
import com.miniexchange.journal.Journal;
import org.junit.jupiter.api.Test;
import org.springframework.util.FileSystemUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 성능 테스트: 1만 / 10만 / 50만 건 주문 처리 벤치마크.
 *
 * (A) 매칭 레이턴시 + 메모리 — OrderBook.submit()을 직접 호출하여 매칭 알고리즘 자체의
 *     처리 시간을 주문별로 측정 (스레드 스케줄링 노이즈 배제). avg/max/p99/p99.9.
 * (B) 저널 포함 엔진 처리량 — 명령을 저널에 fsync한 뒤 매칭까지 끝내는 시간. HTTP와 DB는 빠져 있다.
 *     DB까지 포함한 전체 처리량은 tools/LoadTest.java로 서버를 띄워 잰다.
 */
class MatchingEnginePerformanceTest {

    @Test
    void perf_10K() throws Exception {
        matchingLatencyAndMemory(10_000, "10K");
        engineWithJournal(10_000, "10K");
    }

    @Test
    void perf_100K() throws Exception {
        matchingLatencyAndMemory(100_000, "100K");
        engineWithJournal(100_000, "100K");
    }

    @Test
    void perf_500K() throws Exception {
        matchingLatencyAndMemory(500_000, "500K");
        engineWithJournal(500_000, "500K");
    }

    // ===== (A) 매칭 레이턴시 + 메모리 =====
    private void matchingLatencyAndMemory(int n, String label) {
        OrderBook book = new OrderBook();
        long[] latencies = new long[n];

        // 워밍업 (JIT)
        OrderBook warm = new OrderBook();
        for (int i = 0; i < 2000; i++) warm.submit(buildOrder(i, side(i)));

        long heapBefore = usedHeapBytes();

        long idSeq = 1;
        for (int i = 0; i < n; i++) {
            Order order = buildOrder((int)(idSeq), side(i));
            order.setId(idSeq++);
            long t0 = System.nanoTime();
            book.submit(order);          // ← 순수 매칭 처리 (가격교차 탐색 + 체결 + 잔량 등록)
            latencies[i] = System.nanoTime() - t0;
        }

        long heapAfter = usedHeapBytes();

        java.util.Arrays.sort(latencies);
        double avg = 0; long max = 0;
        for (long l : latencies) { avg += l; if (l > max) max = l; }
        avg /= n;
        long p99 = latencies[(int)(n * 0.99)];
        long p999 = latencies[(int)(n * 0.999)];

        System.out.printf("%n##### (A) 매칭 레이턴시 + 메모리 [%s] #####%n", label);
        System.out.printf("주문 수            : %,d%n", n);
        System.out.printf("매칭 레이턴시 평균 : %.3f us%n", avg / 1000.0);
        System.out.printf("매칭 레이턴시 최대 : %.3f us%n", max / 1000.0);
        System.out.printf("매칭 레이턴시 p99  : %.3f us%n", p99 / 1000.0);
        System.out.printf("매칭 레이턴시 p99.9: %.3f us%n", p999 / 1000.0);
        System.out.printf("순수 매칭 처리량   : %,.0f orders/sec%n", n / (sum(latencies) / 1e9));
        System.out.printf("잔류 미체결 주문   : %,d%n", book.openOrderCount());
        System.out.printf("힙 사용량 before   : %,d KB%n", heapBefore / 1024);
        System.out.printf("힙 사용량 after    : %,d KB (증가 %,d KB)%n",
                heapAfter / 1024, (heapAfter - heapBefore) / 1024);
    }

    // ===== (B) 저널까지 포함한 엔진 처리량 =====
    private void engineWithJournal(int n, String label) throws Exception {
        Path dir = Files.createTempDirectory("perf-journal");
        try (Journal journal = new Journal(dir)) {
            journal.startSegment(CoreState.empty());
            MatchingEngine engine = new MatchingEngine(
                    new ExchangeCore(CoreState.empty(), VolatilityGuard.disabled()), journal,
                    new MatchingEngine.Downstream(o -> {}, () -> 0, () -> Long.MAX_VALUE - 1),
                    new MatchingEngine.Limits(n + 10, 1, 50_000, 1));
            engine.submit(Command.openAccount("a", ExchangeCore.MAX_GRANT, 1_000_000));
            engine.start();
            long start = System.nanoTime();
            CompletableFuture<Outcome> last = null;
            for (int i = 0; i < n; i++) {
                last = engine.submit(Command.submit(1, side(i), OrderType.LIMIT, 50_000L + (i % 10) * 100L, 1, "p" + i));
            }
            last.get(120, TimeUnit.SECONDS);
            double sec = (System.nanoTime() - start) / 1e9;
            engine.stop();
            System.out.printf("%n##### (B) 저널 포함 엔진 처리량 [%s] #####%n%.3f초, %,.0f orders/sec%n", label, sec, n / sec);
        } finally {
            FileSystemUtils.deleteRecursively(dir);
        }
    }

    // --- helpers ---
    private static long sum(long[] a) { long s = 0; for (long x : a) s += x; return s; }

    private OrderSide side(int i) { return i % 2 == 0 ? OrderSide.BUY : OrderSide.SELL; }

    private long usedHeapBytes() {
        System.gc();
        try { Thread.sleep(50); } catch (InterruptedException ignored) {}
        Runtime rt = Runtime.getRuntime();
        return rt.totalMemory() - rt.freeMemory();
    }

    private Order buildOrder(int i, OrderSide s) {
        long price = 50_000L + (i % 10) * 100L;
        return Order.builder()
                .id((long) i)
                .side(s)
                .type(OrderType.LIMIT)
                .price(price)
                .quantity(1L)
                .remainingQuantity(1L)
                .status(OrderStatus.OPEN)
                .createdAt(LocalDateTime.now())
                .build();
    }
}
