package com.miniexchange.engine;

import com.miniexchange.domain.Order;

import java.util.List;

/**
 * 명령 하나를 처리한 결과. 다른 스레드(응답, DB 저장, 화면 전송)로 넘어가므로
 * 코어가 계속 고치는 객체가 아니라 그 시점의 사본만 담는다.
 *
 * @param reject    거절 사유. 정상 처리면 null
 * @param created   이 명령으로 원장에 새로 생긴 주문(거절된 주문 포함). 없으면 null
 * @param updated   상태나 잔량이 바뀐 기존 주문
 * @param account   새로 만든 계좌. 이름이 겹쳐 거절됐으면 기존 계좌
 * @param accounts  잔고가 바뀐 계좌
 * @param vi        VI 정지·해제가 일어났으면 그 상태, 아니면 null
 */
public record Outcome(
        Command command,
        RejectReason reject,
        Order created,
        List<Order> updated,
        AccountState account,
        List<AccountState> accounts,
        List<Trade> trades,
        ViState vi,
        CoreState.Scalars scalars
) {
    public boolean rejected() { return reject != null; }
}
