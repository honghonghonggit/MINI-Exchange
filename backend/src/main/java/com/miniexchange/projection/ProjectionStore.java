package com.miniexchange.projection;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniexchange.domain.EventLog.EventType;
import com.miniexchange.domain.Order;
import com.miniexchange.domain.OrderSide;
import com.miniexchange.domain.OrderStatus;
import com.miniexchange.engine.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.util.*;
import java.util.function.Function;

import static com.miniexchange.engine.CoreState.toMillis;
import static com.miniexchange.engine.CoreState.toTime;

/**
 * 코어의 처리 결과를 DB에 반영하고, 재시작할 때 DB에서 상태를 읽어 온다.
 *
 * 설계 결정:
 *   - 주문, 체결, 잔고, 이벤트 로그와 "몇 번째 명령까지 반영했는지"를 한 트랜잭션에 넣는다.
 *     그래서 DB는 언제 봐도 어느 한 시점의 정확한 상태이고, 그 자체가 재시작용 체크포인트가 된다.
 *   - 같은 묶음을 다시 시도해도 두 번 반영되지 않는다. 반영 번호가 맞을 때만 쓰기 때문이다.
 *   - 서버가 뜰 때마다 epoch를 올린다. 배포가 겹쳐 이전 서버가 살아 있어도 그 서버의 쓰기는 거부된다.
 *   - JPA 대신 JDBC 묶음 쓰기를 쓴다. 주문 하나마다 왕복하는 저장이 처리량의 한계였다.
 */
@Slf4j
@Repository
public class ProjectionStore {

    /** 새 서버가 DB를 이어받아 이 서버는 더 이상 쓸 수 없음 */
    public static class FencedException extends RuntimeException {
        FencedException(String message) { super(message); }
    }

    /** @param previousOwner 직전에 DB를 맡았던 저널의 식별자. 처음이면 null */
    public record Bootstrap(CoreState state, long epoch, String previousOwner) {}

    /** 저널 도입 이전 버전과 배포가 겹치는 동안 그쪽이 쓸 번호로 비워 두는 폭 */
    static final long ID_GAP = 1_000_000;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final TransactionTemplate snapshotTx;
    private final boolean postgres;

    /** 진행 중이거나 마지막으로 실패한 반영을 맡은 DB 연결의 번호. 모르면 0. 반영 스레드만 쓴다 */
    private int writerPid;

    public ProjectionStore(JdbcTemplate jdbc, ObjectMapper json, PlatformTransactionManager tm) {
        this.jdbc = jdbc;
        this.json = json;
        this.tx = new TransactionTemplate(tm);
        this.snapshotTx = new TransactionTemplate(tm);
        this.snapshotTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.snapshotTx.setReadOnly(true);
        this.postgres = "PostgreSQL".equals(jdbc.execute((ConnectionCallback<String>) c -> c.getMetaData().getDatabaseProductName()));
    }

    // --- 시작 ---

    /** 이 서버를 DB의 새 주인으로 등록하고 저장된 상태를 읽는다. */
    public Bootstrap takeOver(String owner) {
        dropOldEnumChecks();
        evictPreviousServer();
        return tx.execute(status -> {
            if (jdbc.queryForObject("SELECT count(*) FROM engine_state", Long.class) == 0) initialize();
            // 먼저 epoch를 올려 행을 잠근다. 이전 서버의 진행 중인 반영이 끝난 뒤의 상태를 읽게 된다.
            jdbc.update("UPDATE engine_state SET epoch = epoch + 1 WHERE id = 1");
            String previous = jdbc.queryForObject("SELECT owner FROM engine_state WHERE id = 1", String.class);
            long epoch = jdbc.queryForObject("SELECT epoch FROM engine_state WHERE id = 1", Long.class);
            jdbc.update("UPDATE engine_state SET owner = ? WHERE id = 1", owner);
            return new Bootstrap(load(), epoch, previous);
        });
    }

    /**
     * 저널 도입 이전 버전이 남긴 DB를 이어받는다. 그때의 미체결 주문은 메모리 호가창과 함께 사라졌으므로
     * 취소로 정리한다. 무중단 배포에서는 이전 버전이 잠시 더 살아 같은 테이블에 계속 쓰므로,
     * 번호를 바로 이어 쓰지 않고 ID_GAP만큼 건너뛰어 겹치지 않게 한다.
     */
    private void initialize() {
        int stale = jdbc.update("UPDATE orders SET status = 'CANCELLED' WHERE status IN ('OPEN', 'PARTIAL')");
        if (stale > 0) log.warn("이전 버전에서 호가창 없이 남은 미체결 주문 {}건을 취소로 정리", stale);
        long nextOrder = jdbc.queryForObject("SELECT COALESCE(MAX(id) + ?, 0) + 1 FROM orders", Long.class, ID_GAP);
        long nextTrade = jdbc.queryForObject("SELECT COALESCE(MAX(id) + ?, 0) + 1 FROM executions", Long.class, ID_GAP);
        jdbc.update("""
                INSERT INTO engine_state (id, last_seq, last_ts, epoch, next_order_id, next_trade_id, next_account_id,
                    last_trade_price, issued_cash, issued_shares, vi_reference, vi_reference_ts, vi_halted, vi_halt_until)
                VALUES (1, 0, 0, 0, ?, ?, 1, 0, 0, 0, 0, 0, FALSE, 0)""", nextOrder, nextTrade);
    }

    /** Hibernate가 만든 enum CHECK 제약은 값이 늘어도 갱신되지 않아 새 상태(REJECTED 등) 저장을 막는다. */
    private void dropOldEnumChecks() {
        dropConstraint("orders", "orders_status_check");
        dropConstraint("event_logs", "event_logs_event_type_check");
    }

    /** 테이블 변경은 조회 하나만 붙들고 있어도 막히므로, 제약이 실제로 있을 때(업그레이드 뒤 첫 시작)만 한다. */
    private void dropConstraint(String table, String name) {
        Long found = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.table_constraints WHERE lower(constraint_name) = ?", Long.class, name);
        if (found > 0) jdbc.execute("ALTER TABLE " + table + " DROP CONSTRAINT IF EXISTS " + name);
    }

    private CoreState load() {
        CoreState.Scalars scalars = jdbc.queryForObject("SELECT * FROM engine_state WHERE id = 1", (r, n) ->
                new CoreState.Scalars(r.getLong("last_seq"), r.getLong("last_ts"),
                        r.getLong("next_order_id"), r.getLong("next_trade_id"), r.getLong("next_account_id"),
                        r.getLong("last_trade_price"), r.getLong("issued_cash"), r.getLong("issued_shares"),
                        r.getLong("vi_reference"), r.getLong("vi_reference_ts"),
                        r.getBoolean("vi_halted"), r.getLong("vi_halt_until")));
        List<AccountState> accounts = jdbc.query("SELECT * FROM accounts ORDER BY id", (r, n) ->
                new AccountState(r.getLong("id"), r.getString("name"), r.getLong("cash"), r.getLong("reserved_cash"),
                        r.getLong("shares"), r.getLong("reserved_shares")));
        // 계좌가 없는 미체결은 이전 버전이 배포가 겹친 동안 쓴 것이라 이 거래소의 주문이 아니다.
        List<CoreState.OpenOrder> orders = jdbc.query("""
                SELECT * FROM orders WHERE status IN ('OPEN', 'PARTIAL') AND account_id IS NOT NULL ORDER BY id""", (r, n) ->
                new CoreState.OpenOrder(r.getLong("id"), r.getLong("account_id"), r.getString("client_order_id"),
                        OrderSide.valueOf(r.getString("side")), r.getLong("price"),
                        r.getLong("quantity"), r.getLong("remaining_quantity"),
                        OrderStatus.valueOf(r.getString("status")),
                        toMillis(r.getTimestamp("created_at").toLocalDateTime()),
                        toMillis(r.getTimestamp("updated_at").toLocalDateTime())));
        return new CoreState(scalars, accounts, orders);
    }

    /** 한 시점의 DB를 일관되게 읽는다. 읽는 동안 반영이 계속돼도 섞이지 않는다. */
    public <T> T inSnapshot(Function<CoreState, T> reader) {
        return snapshotTx.execute(status -> reader.apply(load()));
    }

    /** 체결 번호 범위 [from, to)의 체결을 번호 순으로 읽는다. */
    public List<long[]> trades(long from, long to) {
        return jdbc.query("""
                SELECT id, price, quantity, buy_order_id, sell_order_id FROM executions
                WHERE id >= ? AND id < ? ORDER BY id""",
                (r, n) -> new long[]{r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5)}, from, to);
    }

    // --- 반영 ---

    /** 이어지는 명령 묶음의 결과를 한 트랜잭션으로 반영한다. */
    public void apply(List<Outcome> batch, long epoch) {
        writerPid = 0;
        long before = batch.get(0).scalars().seq() - 1;
        CoreState.Scalars last = batch.get(batch.size() - 1).scalars();
        tx.executeWithoutResult(status -> {
            // 테이블이 작을 때 맺은 연결은 외래 키 검사를 전체 조회로 계획하고 그 계획을 계속 쓴다. 주문이 쌓이면
            // 체결 저장이 수백 배 느려지므로, 모두 번호로 찾는 이 트랜잭션에서는 전체 조회를 고르지 못하게 한다.
            if (postgres) writerPid = jdbc.queryForObject(
                    "SELECT pg_backend_pid(), set_config('enable_seqscan', 'off', true)", (r, n) -> r.getInt(1));
            if (!advance(last, before, epoch)) return; // 지난 시도에서 이미 커밋됨
            writeOrders(batch);
            writeTrades(batch);
            writeAccounts(batch);
            writeEvents(batch);
        });
    }

    /*
     * 통신이 신호 없이 끊기면 DB는 그 사실을 몰라, 반쯤 받은 트랜잭션을 engine_state 잠금과 함께 붙들고 있다.
     * 그러면 재시도도 재시작한 서버도 끝없이 막히므로 그 연결을 DB에서 끊는다. 끊긴 트랜잭션은 되돌려진다.
     */

    /** DB를 이어받기 전에 부른다. 아직 살아 있는 서버의 연결이었다면 그 서버는 epoch가 바뀐 것을 보고 멈춘다. */
    private void evictPreviousServer() {
        for (int pid : writersHoldingLock()) terminate(pid);
    }

    /**
     * 반영을 다시 시도하기 전에 부른다. 앞 시도가 쓰던 연결만 끊는다.
     * 잠금을 쥔 연결을 모두 끊으면, 배포가 겹쳤을 때 DB를 이어받는 중인 새 서버를 끊어 시작을 실패시킨다.
     */
    public void evictFailedWriter() {
        if (writerPid != 0 && writersHoldingLock().contains(writerPid)) terminate(writerPid);
    }

    private List<Integer> writersHoldingLock() {
        if (!postgres) return List.of();
        // 찾기와 끊기를 한 문장에 넣으면 조건을 확인하는 순서가 정해져 있지 않아 자기 연결까지 끊을 수 있다.
        return jdbc.queryForList("""
                SELECT pid FROM pg_locks WHERE locktype = 'relation' AND mode = 'RowExclusiveLock'
                  AND database = (SELECT oid FROM pg_database WHERE datname = current_database())
                  AND relation = to_regclass('engine_state') AND pid <> pg_backend_pid()""", Integer.class);
    }

    private void terminate(int pid) {
        jdbc.queryForObject("SELECT pg_terminate_backend(?)", Boolean.class, pid);
        log.warn("DB 잠금을 쥔 채 남은 이전 연결을 끊음: pid {}", pid);
    }

    private boolean advance(CoreState.Scalars s, long before, long epoch) {
        int updated = jdbc.update("""
                UPDATE engine_state SET last_seq = ?, last_ts = ?, next_order_id = ?, next_trade_id = ?,
                    next_account_id = ?, last_trade_price = ?, issued_cash = ?, issued_shares = ?,
                    vi_reference = ?, vi_reference_ts = ?, vi_halted = ?, vi_halt_until = ?
                WHERE id = 1 AND last_seq = ? AND epoch = ?""",
                s.seq(), s.ts(), s.nextOrderId(), s.nextTradeId(), s.nextAccountId(), s.lastTradePrice(),
                s.issuedCash(), s.issuedShares(), s.viReference(), s.viReferenceTs(), s.viHalted(), s.viHaltUntil(),
                before, epoch);
        if (updated == 1) return true;
        long[] current = jdbc.queryForObject("SELECT last_seq, epoch FROM engine_state WHERE id = 1",
                (r, n) -> new long[]{r.getLong(1), r.getLong(2)});
        // 커밋은 됐는데 응답만 못 받은 경우: 번호가 이미 끝까지 가 있다.
        if (current[1] == epoch && current[0] == s.seq()) return false;
        if (current[1] != epoch) throw new FencedException("새 서버(epoch " + current[1] + ")가 DB를 이어받음");
        throw new IllegalStateException("DB 반영 번호가 어긋남: 기대 " + before + ", 실제 " + current[0]);
    }

    private void writeOrders(List<Outcome> batch) {
        // 같은 주문이 묶음 안에서 여러 번 바뀌면 마지막 모습만 쓴다.
        Map<Long, Order> created = new TreeMap<>();
        Map<Long, Order> updated = new TreeMap<>();
        for (Outcome o : batch) {
            if (o.created() != null) created.put(o.created().getId(), o.created());
            for (Order u : o.updated()) (created.containsKey(u.getId()) ? created : updated).put(u.getId(), u);
        }
        jdbc.batchUpdate("""
                INSERT INTO orders (id, account_id, client_order_id, side, type, price, quantity, remaining_quantity,
                    status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                created.values().stream().map(o -> new Object[]{o.getId(), o.getAccountId(), o.getClientOrderId(),
                        o.getSide().name(), o.getType().name(), o.getPrice(), o.getQuantity(), o.getRemainingQuantity(),
                        o.getStatus().name(), Timestamp.valueOf(o.getCreatedAt()), Timestamp.valueOf(o.getUpdatedAt())}).toList());
        jdbc.batchUpdate("UPDATE orders SET remaining_quantity = ?, status = ?, updated_at = ? WHERE id = ?",
                updated.values().stream().map(o -> new Object[]{o.getRemainingQuantity(), o.getStatus().name(),
                        Timestamp.valueOf(o.getUpdatedAt()), o.getId()}).toList());
    }

    private void writeTrades(List<Outcome> batch) {
        List<Object[]> rows = new ArrayList<>();
        for (Outcome o : batch) {
            Timestamp at = Timestamp.valueOf(toTime(o.scalars().ts()));
            for (Trade t : o.trades()) {
                rows.add(new Object[]{t.id(), t.buyOrderId(), t.sellOrderId(), t.price(), t.quantity(), at});
            }
        }
        jdbc.batchUpdate("""
                INSERT INTO executions (id, buy_order_id, sell_order_id, price, quantity, executed_at)
                VALUES (?, ?, ?, ?, ?, ?)""", rows);
    }

    private void writeAccounts(List<Outcome> batch) {
        Map<Long, AccountState> created = new TreeMap<>();
        Map<Long, AccountState> updated = new TreeMap<>();
        for (Outcome o : batch) {
            boolean opened = o.command().type() == Command.Type.OPEN_ACCOUNT;
            for (AccountState a : o.accounts()) {
                (opened || created.containsKey(a.id()) ? created : updated).put(a.id(), a);
            }
        }
        jdbc.batchUpdate("""
                INSERT INTO accounts (id, name, cash, reserved_cash, shares, reserved_shares)
                VALUES (?, ?, ?, ?, ?, ?)""", created.values().stream().map(a -> new Object[]{
                a.id(), a.name(), a.cash(), a.reservedCash(), a.shares(), a.reservedShares()}).toList());
        jdbc.batchUpdate("UPDATE accounts SET cash = ?, reserved_cash = ?, shares = ?, reserved_shares = ? WHERE id = ?",
                updated.values().stream().map(a -> new Object[]{
                a.cash(), a.reservedCash(), a.shares(), a.reservedShares(), a.id()}).toList());
    }

    private void writeEvents(List<Outcome> batch) {
        List<Object[]> rows = new ArrayList<>();
        for (Outcome o : batch) {
            Timestamp at = Timestamp.valueOf(toTime(o.scalars().ts()));
            for (Event e : events(o)) rows.add(new Object[]{e.type().name(), toJson(e.payload()), at});
        }
        jdbc.batchUpdate("INSERT INTO event_logs (event_type, payload, timestamp) VALUES (?, ?, ?)", rows);
    }

    record Event(EventType type, Map<String, Object> payload) {}

    /** 처리 결과를 event_logs에 남길 사건들로 바꾼다(발생 순서 유지). */
    static List<Event> events(Outcome o) {
        List<Event> events = new ArrayList<>();
        Command c = o.command();
        long seq = o.scalars().seq();
        if (c.type() == Command.Type.OPEN_ACCOUNT && !o.rejected()) {
            events.add(new Event(EventType.ACCOUNT_OPENED, Map.of("seq", seq, "accountId", o.account().id(),
                    "name", o.account().name(), "cash", o.account().cash(), "shares", o.account().shares())));
        }
        if (o.created() != null) {
            Order n = o.created();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("seq", seq);
            payload.put("orderId", n.getId());
            payload.put("accountId", n.getAccountId());
            payload.put("side", n.getSide());
            payload.put("type", n.getType());
            payload.put("price", n.getPrice());
            payload.put("quantity", n.getQuantity());
            if (o.rejected()) payload.put("reason", o.reject());
            events.add(new Event(o.rejected() ? EventType.ORDER_REJECTED : EventType.ORDER_SUBMITTED, payload));
        }
        for (Trade t : o.trades()) {
            events.add(new Event(EventType.EXECUTION, Map.of("seq", seq, "tradeId", t.id(),
                    "buyOrderId", t.buyOrderId(), "sellOrderId", t.sellOrderId(),
                    "price", t.price(), "quantity", t.quantity())));
        }
        List<Order> changed = new ArrayList<>(o.updated());
        if (o.created() != null && !o.rejected()) changed.add(o.created());
        for (Order x : changed) {
            EventType type = switch (x.getStatus()) {
                case FILLED -> EventType.ORDER_FILLED;
                case PARTIAL -> EventType.ORDER_PARTIAL;
                case CANCELLED -> EventType.ORDER_CANCELLED;
                default -> null;
            };
            if (type != null) {
                events.add(new Event(type, Map.of("seq", seq, "orderId", x.getId(), "remainingQuantity", x.getRemainingQuantity())));
            }
        }
        if (o.vi() != null) {
            events.add(new Event(o.vi().halted() ? EventType.VI_TRIGGERED : EventType.VI_RELEASED,
                    Map.of("seq", seq, "referencePrice", o.vi().referencePrice(), "until", o.vi().until())));
        }
        return events;
    }

    private String toJson(Object payload) {
        try {
            return json.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
