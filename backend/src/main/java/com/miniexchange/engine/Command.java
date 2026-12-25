package com.miniexchange.engine;

import com.miniexchange.domain.OrderSide;
import com.miniexchange.domain.OrderType;

/**
 * 코어의 상태를 바꾸는 유일한 입력. 저널에 그대로 기록된다.
 * seq와 ts는 매칭 스레드가 기록 직전에 붙인다(그 전에는 0).
 * 시각까지 기록하므로 VI 정지·해제도 재생할 때 똑같이 일어난다.
 */
public record Command(
        long seq,
        long ts,
        Type type,
        long accountId,
        OrderSide side,
        OrderType orderType,
        long price,
        long quantity,
        long orderId,
        String text,
        long cash,
        long shares
) {
    /** 저널에 ordinal로 기록되므로 순서를 바꾸지 말고 뒤에만 추가한다. */
    public enum Type { OPEN_ACCOUNT, SUBMIT, CANCEL, VI_RELEASE }

    public static Command openAccount(String name, long cash, long shares) {
        return new Command(0, 0, Type.OPEN_ACCOUNT, 0, null, null, 0, 0, 0, name, cash, shares);
    }

    public static Command submit(long accountId, OrderSide side, OrderType type,
                                 long price, long quantity, String clientOrderId) {
        return new Command(0, 0, Type.SUBMIT, accountId, side, type, price, quantity, 0, clientOrderId, 0, 0);
    }

    public static Command cancel(long orderId) {
        return new Command(0, 0, Type.CANCEL, 0, null, null, 0, 0, orderId, "", 0, 0);
    }

    public static Command viRelease() {
        return new Command(0, 0, Type.VI_RELEASE, 0, null, null, 0, 0, 0, "", 0, 0);
    }

    public Command at(long seq, long ts) {
        return new Command(seq, ts, type, accountId, side, orderType, price, quantity, orderId, text, cash, shares);
    }
}
