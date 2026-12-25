package com.miniexchange.ws;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniexchange.api.ApiErrorHandler.ApiError;
import com.miniexchange.api.dto.OrderRequest;
import com.miniexchange.api.dto.OrderResponse;
import com.miniexchange.engine.EngineUnavailableException;
import com.miniexchange.engine.Outcome;
import com.miniexchange.engine.RejectReason;
import com.miniexchange.service.OrderService;
import jakarta.annotation.PreDestroy;
import jakarta.validation.Validator;
import jakarta.websocket.Session;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 연결 하나를 유지한 채 주문과 취소를 주고받는 통로.
 *
 *   보냄: {"ref":1,"order":{"accountId":1,"side":"BUY","type":"LIMIT","price":50000,"quantity":3}}
 *         {"ref":2,"cancel":15}
 *   받음: {"ref":1,"status":201,"order":{...}}   status의 뜻은 HTTP API와 같다.
 *         답이 여러 개 모이면 한 메시지에 한 줄씩 담는다.
 *
 * 설계 결정:
 *   - 부하 시험에서 서버 CPU의 대부분이 매칭이 아니라 주문마다 HTTP 요청을 해석하고 응답을 만드는 데 쓰였다.
 *     연결과 주소 해석을 한 번만 하고, 검증과 처리는 HTTP와 똑같은 경로를 쓴다.
 *   - 받는 스레드는 결과를 기다리지 않는다. 그래서 답을 받기 전에 다음 주문을 보낼 수 있고,
 *     한 연결에서 보낸 순서는 처리 순서로 이어진다.
 *   - 매칭 스레드는 답을 보관함에 넣기만 하고 전송은 따로 한다. 받는 쪽이 느려도 거래가 멈추지 않는다.
 *   - 답을 읽지 않고 계속 보내기만 하는 연결은 메모리를 끝없이 쓰므로 끊는다.
 */
@Component
@RequiredArgsConstructor
public class OrderSessionHandler extends TextWebSocketHandler {

    /** 한 연결에서 답을 받지 않은 채 보낼 수 있는 요청 수 */
    static final int MAX_UNANSWERED = 1_000;
    private static final int MAX_PER_MESSAGE = 20; // 많은 WebSocket 클라이언트의 기본 수신 한도(8KB)를 넘지 않게
    private static final long SEND_TIMEOUT_MS = 2_000;
    private static final int SENDERS = 16; // 느린 연결 몇 개가 다른 연결의 답까지 붙잡지 않게
    private static final String CLIENT = "client";

    record Request(Long ref, OrderRequest order, Long cancel) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Reply(Long ref, int status, OrderResponse order, ApiError error) {}

    private final OrderService orders;
    private final ObjectMapper json;
    private final Validator validator;
    private final ExecutorService senders = Executors.newFixedThreadPool(SENDERS, r -> {
        Thread t = new Thread(r, "order-reply");
        t.setDaemon(true);
        return t;
    });

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        session.getAttributes().put(CLIENT, new Client(session));
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws IOException {
        Client client = (Client) session.getAttributes().get(CLIENT);
        if (client.unanswered.incrementAndGet() > MAX_UNANSWERED) {
            session.close(CloseStatus.POLICY_VIOLATION.withReason("too many unanswered requests"));
            return;
        }
        Request r;
        try {
            r = json.readValue(message.getPayload(), Request.class);
        } catch (JsonProcessingException e) {
            client.reply(invalid(null, "JSON을 읽을 수 없습니다"));
            return;
        }
        if (r == null || (r.order() == null) == (r.cancel() == null)) {
            client.reply(invalid(r == null ? null : r.ref(), "order와 cancel 중 하나만 보내야 합니다"));
            return;
        }
        if (r.order() != null && !validator.validate(r.order()).isEmpty()) {
            client.reply(invalid(r.ref(), "주문 값이 잘못됐습니다"));
            return;
        }
        try {
            accept(r).whenComplete((outcome, error) ->
                    client.reply(error == null ? result(r, outcome) : failure(r.ref(), error)));
        } catch (EngineUnavailableException e) {
            client.reply(failure(r.ref(), e));
        }
    }

    private CompletableFuture<Outcome> accept(Request r) {
        if (r.cancel() != null) return orders.cancelAsync(r.cancel());
        OrderRequest o = r.order();
        return orders.submitAsync(o.accountId(), o.side(), o.type(), o.price(), o.quantity(), null);
    }

    // --- 답 만들기: HTTP API와 같은 번호를 쓴다 ---

    private static Reply result(Request r, Outcome o) {
        if (r.cancel() != null) return new Reply(r.ref(), o.rejected() ? 404 : 204, null, null);
        if (!o.rejected()) return new Reply(r.ref(), 201, OrderResponse.from(o.created()), null);
        RejectReason why = o.reject();
        return new Reply(r.ref(), 422, null, new ApiError(why.name(), why.message()));
    }

    private static Reply failure(Long ref, Throwable e) {
        if (e instanceof EngineUnavailableException u) {
            return new Reply(ref, 503, null, new ApiError(u.overloaded() ? "OVERLOADED" : "NOT_ACCEPTING", u.getMessage()));
        }
        return new Reply(ref, 504, null, new ApiError("RESULT_UNKNOWN", "처리 결과를 확인하지 못했습니다"));
    }

    private static Reply invalid(Long ref, String why) {
        return new Reply(ref, 400, null, new ApiError("INVALID_REQUEST", why));
    }

    // --- 답 보내기 ---

    /** 연결 하나의 보관함. 한 번에 전송 하나만 진행하고, 그동안 쌓인 답은 다음 전송에 묶는다. */
    private class Client {
        final AtomicInteger unanswered = new AtomicInteger();
        private final Queue<Reply> outbox = new ConcurrentLinkedQueue<>();
        private final AtomicBoolean sending = new AtomicBoolean();
        private final WebSocketSession session;

        Client(WebSocketSession session) {
            this.session = session;
            // 상대가 읽지 않을 때 전송과 종료 인사를 기다리는 시간. Tomcat 기본값대로면 끊는 데 1분 가까이 걸린다.
            // 비동기 전송은 막힌 채 시간 제한이 듣지 않는 경우가 있어, 전용 스레드에서 기다리는 전송을 쓴다.
            var limits = ((NativeWebSocketSession) session).getNativeSession(Session.class).getUserProperties();
            limits.put("org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT", SEND_TIMEOUT_MS);
            limits.put("org.apache.tomcat.websocket.SESSION_CLOSE_TIMEOUT", SEND_TIMEOUT_MS);
        }

        void reply(Reply r) {
            outbox.add(r);
            sendIfIdle();
        }

        private void sendIfIdle() {
            if (!outbox.isEmpty() && sending.compareAndSet(false, true)) senders.execute(this::sendNext);
        }

        private void sendNext() {
            try {
                StringBuilder text = new StringBuilder();
                int count = 0;
                for (Reply r; count < MAX_PER_MESSAGE && (r = outbox.poll()) != null; count++) {
                    if (count > 0) text.append('\n');
                    text.append(json.writeValueAsString(r));
                }
                session.sendMessage(new TextMessage(text));
                unanswered.addAndGet(-count);
                sending.set(false);
                sendIfIdle();
            } catch (Exception e) { // 끊겼거나 읽지 않는 연결. sending을 켜 둔 채 끝내 더 보내지 않는다. 처리된 주문은 유효하다
                disconnect();
            }
        }

        private void disconnect() {
            try {
                session.close(CloseStatus.SESSION_NOT_RELIABLE);
            } catch (IOException ignored) { }
        }
    }

    @PreDestroy
    void close() { senders.shutdown(); }
}
