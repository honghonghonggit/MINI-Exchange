package com.miniexchange.service;

import com.miniexchange.domain.Order;
import com.miniexchange.domain.OrderSide;
import com.miniexchange.domain.OrderType;
import com.miniexchange.engine.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 주문 제출/취소 흐름:
 *   1. 요청 스레드: 명령을 매칭 엔진 큐에 넣고 기다린다
 *   2. 매칭 스레드: 저널에 기록(fsync) → 잔고 확인·체결 → 응답
 *   3. 반영 스레드: 결과를 모아 DB에 저장
 * 응답에는 실제 처리 결과(체결됐는지, 거절됐는지)가 담긴다.
 */
@Service
@RequiredArgsConstructor
public class OrderService {

    private static final long TIMEOUT_SECONDS = 5;

    private final MatchingEngine matchingEngine;

    public Order submitOrder(long accountId, OrderSide side, OrderType type, long price, long quantity) {
        return submitOrder(accountId, side, type, price, quantity, null);
    }

    /**
     * 태그 포함 주문 제출. tag는 clientOrderId 접두사로 들어가
     * 주문 원장에서 출처(예: 트레이더 유형)를 식별할 수 있게 한다.
     */
    public Order submitOrder(long accountId, OrderSide side, OrderType type, long price, long quantity, String tag) {
        Outcome o = await(submitAsync(accountId, side, type, price, quantity, tag));
        if (o.rejected()) throw new RejectedException(o.reject());
        return o.created();
    }

    /**
     * 기다리지 않고 접수만 한다. 결과가 나오면 매칭 스레드가 future를 완료하므로,
     * 이어지는 작업에서 전송처럼 오래 걸릴 수 있는 일을 하면 거래 전체가 멈춘다.
     */
    public CompletableFuture<Outcome> submitAsync(long accountId, OrderSide side, OrderType type, long price, long quantity, String tag) {
        String clientOrderId = (tag == null ? "" : tag + "-") + UUID.randomUUID();
        return matchingEngine.submit(Command.submit(accountId, side, type, price, quantity, clientOrderId));
    }

    public CompletableFuture<Outcome> cancelAsync(long orderId) {
        return matchingEngine.submit(Command.cancel(orderId));
    }

    /** 미체결 상태가 아니면(이미 체결·취소됐거나 없는 주문) false. */
    public boolean cancelOrder(Long orderId) {
        return !await(cancelAsync(orderId)).rejected();
    }

    public OrderBookSnapshot getSnapshot() {
        return matchingEngine.snapshot();
    }

    static <T> T await(CompletableFuture<T> future) {
        try {
            return future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof EngineUnavailableException u) throw u;
            throw new UnknownResultException(e.getCause());
        } catch (TimeoutException e) {
            throw new UnknownResultException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UnknownResultException(e);
        }
    }

    /** 규칙에 따라 거절된 주문 (잔고 부족 등) */
    public static class RejectedException extends RuntimeException {
        private final RejectReason reason;

        public RejectedException(RejectReason reason) {
            super(reason.message());
            this.reason = reason;
        }

        public RejectReason reason() { return reason; }
    }

    /** 응답을 확인하지 못함. 주문이 처리됐을 수도 있으므로 "실패"라고 답하면 안 된다. */
    public static class UnknownResultException extends RuntimeException {
        UnknownResultException(Throwable cause) { super("처리 결과를 확인하지 못했습니다", cause); }
    }
}
