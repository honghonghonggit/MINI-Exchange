package com.miniexchange.engine;

import com.miniexchange.domain.Order;
import com.miniexchange.domain.OrderSide;
import com.miniexchange.domain.OrderStatus;
import com.miniexchange.domain.OrderType;

import java.time.LocalDateTime;
import java.util.*;

/**
 * 거래소의 상태 기계: 호가창 + 계좌 + VI.
 *
 * 설계 결정:
 *   - 상태는 apply(Command)로만 바뀌고, 결과는 이전 상태와 명령에만 의존한다. 시계, 난수, DB를 읽지 않는다.
 *     그래서 같은 명령을 같은 순서로 넣으면 언제나 같은 상태가 된다. 재시작 복구와 리플레이가 이 성질에 기댄다.
 *   - 잔고 확인과 체결이 한 스레드의 한 호출 안에서 끝난다. 확인과 차감 사이에 다른 주문이 끼어들 틈이 없어
 *     같은 돈을 두 번 쓰는 문제를 락 없이 막는다.
 *   - 스레드 안전하지 않다. 매칭 스레드 하나만 접근한다.
 */
public class ExchangeCore {

    /** price * quantity와 그 합이 long을 넘지 않도록 하는 상한 */
    public static final long MAX_PRICE = 1_000_000_000L;
    public static final long MAX_QUANTITY = 1_000_000L;
    public static final long MAX_GRANT = 1_000_000_000_000L;

    private static final class Balance {
        final long id;
        final String name;
        long cash, reservedCash, shares, reservedShares;

        Balance(AccountState s) {
            id = s.id(); name = s.name();
            cash = s.cash(); reservedCash = s.reservedCash();
            shares = s.shares(); reservedShares = s.reservedShares();
        }

        AccountState view() {
            return new AccountState(id, name, cash, reservedCash, shares, reservedShares);
        }
    }

    private final OrderBook book = new OrderBook();
    private final VolatilityGuard guard;
    private final TreeMap<Long, Balance> accounts = new TreeMap<>();
    private final Map<String, Long> accountIdByName = new HashMap<>();

    private long seq, ts;
    private long nextOrderId, nextTradeId, nextAccountId;
    private long lastTradePrice;
    private long issuedCash, issuedShares;

    /** guard는 빈 상태로 넘기면 state의 VI 값으로 채운다. */
    public ExchangeCore(CoreState state, VolatilityGuard guard) {
        CoreState.Scalars s = state.scalars();
        this.guard = guard;
        guard.restore(s.viReference(), s.viReferenceTs(), s.viHalted(), s.viHaltUntil());
        seq = s.seq(); ts = s.ts();
        nextOrderId = s.nextOrderId(); nextTradeId = s.nextTradeId(); nextAccountId = s.nextAccountId();
        lastTradePrice = s.lastTradePrice();
        issuedCash = s.issuedCash(); issuedShares = s.issuedShares();
        for (AccountState a : state.accounts()) {
            accounts.put(a.id(), new Balance(a));
            accountIdByName.put(a.name(), a.id());
        }
        // 같은 가격 안의 순서는 항상 주문 번호 순이므로 번호 순으로 넣으면 시간 우선순위까지 되살아난다.
        for (CoreState.OpenOrder o : state.openOrders()) book.rest(o.toOrder());
    }

    public Outcome apply(Command c) {
        if (c.seq() != seq + 1) {
            throw new IllegalStateException("명령 순서가 이어지지 않음: 기대 " + (seq + 1) + ", 실제 " + c.seq());
        }
        seq = c.seq();
        ts = c.ts();
        return switch (c.type()) {
            case OPEN_ACCOUNT -> openAccount(c);
            case SUBMIT -> submit(c);
            case CANCEL -> cancel(c);
            case VI_RELEASE -> releaseVi(c);
        };
    }

    // --- 명령 처리 ---

    private Outcome openAccount(Command c) {
        Long existing = accountIdByName.get(c.text());
        if (existing != null) {
            return new Outcome(c, RejectReason.DUPLICATE_ACCOUNT, null, List.of(),
                    accounts.get(existing).view(), List.of(), List.of(), null, scalars());
        }
        if (c.cash() < 0 || c.cash() > MAX_GRANT || c.shares() < 0 || c.shares() > MAX_GRANT) {
            return new Outcome(c, RejectReason.INVALID_ORDER, null, List.of(), null, List.of(), List.of(), null, scalars());
        }
        AccountState a = new AccountState(nextAccountId++, c.text(), c.cash(), 0, c.shares(), 0);
        accounts.put(a.id(), new Balance(a));
        accountIdByName.put(a.name(), a.id());
        issuedCash = Math.addExact(issuedCash, a.cash());
        issuedShares = Math.addExact(issuedShares, a.shares());
        return new Outcome(c, null, null, List.of(), a, List.of(a), List.of(), null, scalars());
    }

    private Outcome submit(Command c) {
        boolean market = c.orderType() == OrderType.MARKET;
        LocalDateTime now = CoreState.toTime(ts);
        Order order = Order.builder()
                .id(nextOrderId++).accountId(c.accountId()).clientOrderId(c.text())
                .side(c.side()).type(c.orderType())
                .price(market ? 0 : c.price())
                .quantity(c.quantity()).remainingQuantity(c.quantity())
                .status(OrderStatus.OPEN).createdAt(now).updatedAt(now)
                .build();

        RejectReason reject = check(order);
        if (reject != null) {
            order.setStatus(OrderStatus.REJECTED);
            return new Outcome(c, reject, order, List.of(), null, List.of(), List.of(), null, scalars());
        }

        Balance owner = accounts.get(order.getAccountId());
        reserve(owner, order, order.getQuantity());

        if (guard.halted()) {
            book.rest(order); // 정지 중에는 쌓기만 한다. 해제될 때 일괄 체결된다.
            return new Outcome(c, null, copy(order), List.of(), null, List.of(owner.view()), List.of(), null, scalars());
        }

        List<MatchResult> matches = book.submit(order);
        if (order.getStatus() == OrderStatus.CANCELLED) {
            release(owner, order, order.getRemainingQuantity()); // 체결되지 못한 시장가 잔량
        }
        Set<Long> touched = new TreeSet<>(Set.of(owner.id));
        Map<Long, Order> makers = new TreeMap<>();
        List<Trade> trades = settle(matches, touched, makers);
        makers.remove(order.getId());

        ViState vi = null;
        if (!matches.isEmpty()) {
            if (guard.wouldTrigger(lastTradePrice)) { // 가장 깊은 체결가로 판정
                guard.trigger(ts);
                vi = new ViState(true, guard.referencePrice(), guard.haltUntil());
            } else {
                guard.maybeUpdateReference(lastTradePrice, ts);
            }
        }
        return new Outcome(c, null, copy(order), copies(makers), null, views(touched), trades, vi, scalars());
    }

    private RejectReason check(Order o) {
        boolean limit = o.getType() == OrderType.LIMIT;
        if (o.getQuantity() < 1 || o.getQuantity() > MAX_QUANTITY) return RejectReason.INVALID_ORDER;
        if (limit && (o.getPrice() < 1 || o.getPrice() > MAX_PRICE)) return RejectReason.INVALID_ORDER;
        Balance b = accounts.get(o.getAccountId());
        if (b == null) return RejectReason.UNKNOWN_ACCOUNT;
        if (!limit && guard.halted()) return RejectReason.TRADING_HALTED;
        if (o.getSide() == OrderSide.SELL) {
            return b.shares - b.reservedShares < o.getQuantity() ? RejectReason.INSUFFICIENT_SHARES : null;
        }
        // 시장가 매수는 가격이 없으므로 지금 호가창에서 실제로 치를 금액을 계산해 본다.
        long cost = limit ? o.getPrice() * o.getQuantity() : book.marketBuyCost(o.getQuantity());
        return b.cash - b.reservedCash < cost ? RejectReason.INSUFFICIENT_CASH : null;
    }

    private Outcome cancel(Command c) {
        Order order = book.find(c.orderId());
        if (order == null) {
            return new Outcome(c, RejectReason.ORDER_NOT_OPEN, null, List.of(), null, List.of(), List.of(), null, scalars());
        }
        book.cancel(order.getId());
        order.setUpdatedAt(CoreState.toTime(ts));
        Balance owner = accounts.get(order.getAccountId());
        release(owner, order, order.getRemainingQuantity());
        return new Outcome(c, null, null, List.of(copy(order)), null, List.of(owner.view()), List.of(), null, scalars());
    }

    private Outcome releaseVi(Command c) {
        Set<Long> touched = new TreeSet<>();
        Map<Long, Order> changed = new TreeMap<>();
        List<Trade> trades = settle(book.uncross(), touched, changed);
        guard.release(lastTradePrice, ts);
        return new Outcome(c, null, null, copies(changed), null, views(touched), trades,
                new ViState(false, guard.referencePrice(), 0), scalars());
    }

    // --- 잔고 ---

    /** 지정가 매수는 지정가만큼 현금을, 매도는 수량만큼 주식을 묶는다. 시장가 매수는 price가 0이라 묶이는 금액도 0이다. */
    private void reserve(Balance b, Order o, long qty) {
        if (o.getSide() == OrderSide.BUY) b.reservedCash += o.getPrice() * qty;
        else b.reservedShares += qty;
    }

    private void release(Balance b, Order o, long qty) {
        reserve(b, o, -qty);
    }

    /** 체결마다 묶어 둔 몫을 풀고 돈과 주식을 맞바꾼다. 지정가보다 싸게 샀으면 차액은 자동으로 풀린다. */
    private List<Trade> settle(List<MatchResult> matches, Set<Long> touched, Map<Long, Order> changed) {
        List<Trade> trades = new ArrayList<>(matches.size());
        LocalDateTime now = CoreState.toTime(ts);
        for (MatchResult m : matches) {
            Order buy = m.buyOrder(), sell = m.sellOrder();
            Balance buyer = accounts.get(buy.getAccountId()), seller = accounts.get(sell.getAccountId());
            long amount = m.price() * m.quantity();
            release(buyer, buy, m.quantity());
            release(seller, sell, m.quantity());
            buyer.cash -= amount;
            seller.cash += amount;
            seller.shares -= m.quantity();
            buyer.shares += m.quantity();

            buy.setUpdatedAt(now);
            sell.setUpdatedAt(now);
            changed.put(buy.getId(), buy);
            changed.put(sell.getId(), sell);
            touched.add(buyer.id);
            touched.add(seller.id);
            lastTradePrice = m.price();
            trades.add(new Trade(nextTradeId++, m.price(), m.quantity(), buy.getId(), sell.getId(), buyer.id, seller.id));
        }
        return trades;
    }

    /**
     * 항상 참이어야 하는 조건을 처음부터 다시 계산해 확인한다. 어긋난 항목을 돌려주며, 비어 있으면 정상.
     */
    public List<String> audit() {
        List<String> problems = new ArrayList<>();
        Map<Long, long[]> expected = new HashMap<>(); // 계좌 → {묶인 현금, 묶인 주식}
        for (Order o : book.openOrders()) {
            long[] r = expected.computeIfAbsent(o.getAccountId(), k -> new long[2]);
            if (o.getSide() == OrderSide.BUY) r[0] += o.getPrice() * o.getRemainingQuantity();
            else r[1] += o.getRemainingQuantity();
        }
        long cash = 0, shares = 0;
        for (Balance b : accounts.values()) {
            cash += b.cash;
            shares += b.shares;
            long[] r = expected.getOrDefault(b.id, new long[2]);
            if (b.reservedCash != r[0] || b.reservedShares != r[1]) problems.add("계좌 " + b.id + ": 묶인 잔고가 미체결 주문과 다름");
            if (b.cash < b.reservedCash || b.shares < b.reservedShares) problems.add("계좌 " + b.id + ": 가진 것보다 많이 묶임");
        }
        if (cash != issuedCash) problems.add("현금 합계 " + cash + " ≠ 발행액 " + issuedCash);
        if (shares != issuedShares) problems.add("주식 합계 " + shares + " ≠ 발행량 " + issuedShares);
        if (!guard.halted() && book.bestBidPrice() != null && book.bestAskPrice() != null
                && book.bestBidPrice() >= book.bestAskPrice()) problems.add("체결됐어야 할 호가가 교차한 채 남음");
        return problems;
    }

    // --- 조회 ---

    public CoreState state() {
        return new CoreState(scalars(),
                accounts.values().stream().map(Balance::view).toList(),
                book.openOrders().stream().sorted(Comparator.comparing(Order::getId))
                        .map(CoreState.OpenOrder::from).toList());
    }

    public AccountState account(long id) {
        Balance b = accounts.get(id);
        return b == null ? null : b.view();
    }

    public boolean viReleaseDue(long now)    { return guard.halted() && now >= guard.haltUntil(); }
    public long seq()                        { return seq; }
    public long ts()                         { return ts; }
    public long lastTradePrice()             { return lastTradePrice; }
    public int openOrderCount()              { return book.openOrderCount(); }
    public OrderBookSnapshot bookSnapshot()  { return book.snapshot(); }

    private CoreState.Scalars scalars() {
        return new CoreState.Scalars(seq, ts, nextOrderId, nextTradeId, nextAccountId, lastTradePrice,
                issuedCash, issuedShares,
                guard.referencePrice(), guard.lastReferenceUpdate(), guard.halted(), guard.haltUntil());
    }

    private static Order copy(Order o) { return o.toBuilder().build(); }

    private static List<Order> copies(Map<Long, Order> orders) {
        return orders.values().stream().map(ExchangeCore::copy).toList();
    }

    private List<AccountState> views(Set<Long> ids) {
        return ids.stream().map(this::account).toList();
    }
}
