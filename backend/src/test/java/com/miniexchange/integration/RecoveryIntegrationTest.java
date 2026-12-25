package com.miniexchange.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniexchange.config.MatchingEngineConfig;
import com.miniexchange.engine.*;
import com.miniexchange.journal.Journal;
import com.miniexchange.projection.ProjectionStore;
import com.miniexchange.service.Exchange;
import com.miniexchange.service.ReplayService;
import com.miniexchange.ws.MarketDataPublisher;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.io.IOException;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * 강제 종료 뒤 복구를 실제 DB(H2)와 저널 파일로 확인한다.
 * "강제 종료"는 켜져 있는 서버의 저널 폴더를 그 순간 그대로 복사해, 복사본으로 새 서버를 띄우는 것으로 흉내 낸다.
 * (프로세스를 실제로 kill -9 하는 시험은 tools/fault_test.py)
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:recovery;DB_CLOSE_DELAY=-1;MODE=PostgreSQL")
class RecoveryIntegrationTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager tm;
    @Autowired SimpMessagingTemplate messaging;
    @TempDir Path temp;

    private final List<Exchange> opened = new ArrayList<>();
    private volatile boolean dbDown;
    private ProjectionStore store;

    @BeforeEach
    void cleanDb() {
        for (String t : List.of("executions", "orders", "accounts", "event_logs", "engine_state")) jdbc.update("DELETE FROM " + t);
        store = new ProjectionStore(jdbc, json, tm) {
            @Override public void apply(List<Outcome> batch, long epoch) {
                if (dbDown) throw new TransientDataAccessResourceException("DB 연결 끊김");
                super.apply(batch, epoch);
            }
        };
    }

    @AfterEach
    void closeAll() throws Exception {
        dbDown = false;
        for (Exchange e : opened) e.close();
    }

    private Exchange start(Path dir) throws IOException {
        Exchange e = new Exchange(new Journal(dir), store, new MarketDataPublisher(messaging),
                MatchingEngineConfig::newGuard, new MatchingEngine.Limits(100_000, 1_000_000, 700, 3));
        opened.add(e);
        return e;
    }

    private Path crashCopy(Path dir, String name) throws IOException {
        Path copy = Files.createDirectory(temp.resolve(name));
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.toList()) if (!f.endsWith("lock") && !f.toString().endsWith(".tmp")) Files.copy(f, copy.resolve(f.getFileName()));
        }
        return copy;
    }

    private static CoreState state(Exchange e) throws Exception {
        return e.engine().query(ExchangeCore::state).get(5, SECONDS);
    }

    private CoreState dbState() { return store.inSnapshot(db -> db); }

    private static void submitAll(Exchange e, List<Command> commands) throws Exception {
        for (Command c : commands) e.engine().submit(c);
        e.engine().query(ExchangeCore::seq).get(10, SECONDS);
    }

    private static void drain(Exchange e) {
        await().atMost(20, TimeUnit.SECONDS).until(() -> e.projector().lag() == 0);
    }

    @Test
    void DB에_하나도_반영되지_않은_채_죽어도_모두_되살아난다() throws Exception {
        Path a = temp.resolve("a");
        Exchange first = start(a);
        dbDown = true;
        submitAll(first, Commands.random(1, 3_000));
        CoreState before = state(first);
        assertThat(before.openOrders()).isNotEmpty();
        Path copy = crashCopy(a, "b");
        dbDown = false;

        Exchange second = start(copy);
        assertThat(second.recovered()).isEqualTo(before);
        drain(second);
        assertThat(dbState()).isEqualTo(before); // DB도 저널에서 따라잡았다
        assertThat(new ReplayService(second, store).replay().matched()).isTrue();
    }

    @Test
    void 일부만_반영된_상태에서_여러_번_죽어도_이어진다() throws Exception {
        Path dir = temp.resolve("a");
        List<Command> all = Commands.random(2, 6_000);
        for (int round = 0; round < 6; round++) {
            Exchange e = start(dir);
            submitAll(e, all.subList(round * 1_000, round * 1_000 + 500));
            drain(e);
            dbDown = true;
            submitAll(e, all.subList(round * 1_000 + 500, (round + 1) * 1_000));
            CoreState before = state(e);
            dir = crashCopy(dir, "copy" + round);
            dbDown = false;
            Exchange next = start(dir);
            assertThat(next.recovered()).as("%d번째 종료", round).isEqualTo(before);
            drain(next);
            assertThat(dbState()).isEqualTo(before);
            dir = crashCopy(dir, "again" + round);
        }
        // 체결은 빠지거나 두 번 들어가지 않았다
        long max = jdbc.queryForObject("SELECT MAX(id) FROM executions", Long.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM executions", Long.class)).isEqualTo(max);
    }

    @Test
    void 새_서버가_DB를_이어받으면_이전_서버는_쓰지_못하고_멈춘다() throws Exception {
        Exchange old = start(temp.resolve("a"));
        submitAll(old, Commands.random(3, 100));
        drain(old);
        Exchange fresh = start(temp.resolve("b")); // 저널이 없는 새 서버 (다른 기계로 배포)
        assertThat(fresh.recovered()).isEqualTo(state(old));

        old.engine().submit(Commands.buy(1, 50_000, 1)).get(5, SECONDS);
        await().atMost(5, SECONDS).until(() -> !old.engine().accepting());
        submitAll(fresh, Commands.random(4, 200).subList(8, 200));
        drain(fresh);
        assertThat(dbState()).isEqualTo(state(fresh));
    }

    @Test
    void 갈라진_과거의_저널은_재생하지_않고_보관한다() throws Exception {
        Path a = temp.resolve("a");
        Exchange first = start(a);
        submitAll(first, Commands.random(5, 100));
        drain(first);
        dbDown = true;
        submitAll(first, List.of(Commands.buy(1, 40_000, 1))); // DB에 못 간 채 죽은 주문
        Path stale = crashCopy(a, "stale");
        dbDown = false;
        Exchange other = start(temp.resolve("b"));
        submitAll(other, Commands.random(6, 300).subList(8, 300));
        drain(other);
        CoreState expected = state(other);

        assertThat(start(stale).recovered()).isEqualTo(expected);
        try (Stream<Path> files = Files.list(stale)) {
            assertThat(files.anyMatch(p -> p.getFileName().toString().startsWith("orphaned-"))).isTrue();
        }
    }

    @Test
    void 필요한_저널이_없으면_조용히_잃지_않고_시작을_멈춘다() throws Exception {
        Path a = temp.resolve("a");
        Exchange e = start(a);
        dbDown = true;
        submitAll(e, Commands.random(7, 100));
        // 조각을 하나 넘겨 앞 조각을 지운 상황을 만든다
        for (int i = 0; i < 8; i++) submitAll(e, Commands.random(8 + i, 200).subList(8, 200));
        Path copy = crashCopy(a, "b");
        try (Journal j = new Journal(copy)) {
            assertThat(j.segments().size()).isGreaterThan(1);
            Files.delete(j.segments().get(0).path());
        }
        assertThatThrownBy(() -> start(copy)).isInstanceOf(IOException.class).hasMessageContaining("이어지지 않아");
    }

    @Test
    void 저널_도입_이전_버전과_배포가_겹쳐도_번호와_호가창이_섞이지_않는다() throws Exception {
        insertByOldVersion(41);
        Exchange e = start(temp.resolve("a"));
        assertThat(jdbc.queryForObject("SELECT status FROM orders WHERE id = 41", String.class)).isEqualTo("CANCELLED");

        insertByOldVersion(42); // 새 서버가 뜬 뒤에도 아직 꺼지지 않은 이전 버전이 쓴 주문
        submitAll(e, List.of(Command.openAccount("a", 1_000_000, 0)));
        long id = e.engine().submit(Commands.buy(1, 50_000, 1)).get(5, SECONDS).created().getId();
        assertThat(id).isGreaterThan(1_000_000);
        drain(e);

        CoreState next = start(temp.resolve("b")).recovered();
        assertThat(next.openOrders()).extracting(CoreState.OpenOrder::id).containsExactly(id);
    }

    private void insertByOldVersion(long id) {
        jdbc.update("""
                INSERT INTO orders (id, client_order_id, side, type, price, quantity, remaining_quantity, status, created_at, updated_at)
                VALUES (?, ?, 'BUY', 'LIMIT', 1, 1, 1, 'OPEN', now(), now())""", id, "old-" + id);
    }
}
