package com.miniexchange.engine;

import com.miniexchange.domain.Order;
import com.miniexchange.domain.OrderSide;
import com.miniexchange.domain.OrderStatus;
import com.miniexchange.domain.OrderType;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

/**
 * seq번째 명령까지 처리한 코어의 전체 상태(불변). DB에서 읽은 것과 저널을 재생한 것을
 * equals 하나로 비교할 수 있도록 계좌와 주문은 항상 id 순으로 담는다.
 */
public record CoreState(Scalars scalars, List<AccountState> accounts, List<OpenOrder> openOrders) {

    /** 계좌·주문 목록을 뺀 값. 명령마다 DB 투영에 함께 넘긴다. */
    public record Scalars(long seq, long ts, long nextOrderId, long nextTradeId, long nextAccountId,
                          long lastTradePrice, long issuedCash, long issuedShares,
                          long viReference, long viReferenceTs, boolean viHalted, long viHaltUntil) {}

    public record OpenOrder(long id, long accountId, String clientOrderId, OrderSide side, long price,
                            long quantity, long remaining, OrderStatus status, long createdAt, long updatedAt) {

        static OpenOrder from(Order o) {
            return new OpenOrder(o.getId(), o.getAccountId(), o.getClientOrderId(), o.getSide(), o.getPrice(),
                    o.getQuantity(), o.getRemainingQuantity(), o.getStatus(),
                    toMillis(o.getCreatedAt()), toMillis(o.getUpdatedAt()));
        }

        Order toOrder() {
            return Order.builder().id(id).accountId(accountId).clientOrderId(clientOrderId).side(side)
                    .type(OrderType.LIMIT).price(price).quantity(quantity).remainingQuantity(remaining)
                    .status(status).createdAt(toTime(createdAt)).updatedAt(toTime(updatedAt)).build();
        }
    }

    public static CoreState empty() {
        return new CoreState(new Scalars(0, 0, 1, 1, 1, 0, 0, 0, 0, 0, false, 0), List.of(), List.of());
    }

    public long seq() { return scalars.seq(); }

    public static LocalDateTime toTime(long epochMs) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneId.systemDefault());
    }

    public static long toMillis(LocalDateTime time) {
        return time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }
}
