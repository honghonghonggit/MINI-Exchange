package com.miniexchange.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.miniexchange.engine.AccountState;
import com.miniexchange.service.AccountService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.web.socket.*;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

/** 주문 전용 연결(/order-session)을 실제 서버와 WebSocket으로 확인한다. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=jdbc:h2:mem:session;DB_CLOSE_DELAY=-1;MODE=PostgreSQL")
class OrderSessionIntegrationTest {

    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired AccountService accounts;

    private final BlockingQueue<JsonNode> replies = new LinkedBlockingQueue<>();
    private WebSocketSession session;

    @BeforeEach
    void connect() throws Exception {
        session = new StandardWebSocketClient().execute(new TextWebSocketHandler() {
            @Override protected void handleTextMessage(WebSocketSession s, TextMessage m) throws Exception {
                for (String line : m.getPayload().split("\n")) replies.add(json.readTree(line));
            }
        }, "ws://localhost:" + port + "/order-session").get(5, SECONDS);
    }

    @AfterEach
    void disconnect() throws Exception { session.close(); }

    private void send(String text) throws Exception { session.sendMessage(new TextMessage(text)); }

    private JsonNode next() throws Exception {
        JsonNode r = replies.poll(5, SECONDS);
        assertThat(r).as("5초 안에 답이 와야 함").isNotNull();
        return r;
    }

    private static String order(long ref, long account, String side, long price, long quantity) {
        return """
                {"ref":%d,"order":{"accountId":%d,"side":"%s","type":"LIMIT","price":%d,"quantity":%d}}"""
                .formatted(ref, account, side, price, quantity);
    }

    @Test
    void 주문하고_취소하면_HTTP와_같은_번호로_답하고_잔고도_돌아온다() throws Exception {
        AccountState a = accounts.open(null);
        send(order(1, a.id(), "BUY", 1_000, 3));
        JsonNode placed = next();
        assertThat(placed.get("ref").asLong()).isEqualTo(1);
        assertThat(placed.get("status").asInt()).isEqualTo(201);
        assertThat(placed.get("order").get("status").asText()).isEqualTo("OPEN");
        assertThat(accounts.find(a.id()).orElseThrow().reservedCash()).isEqualTo(3_000);

        String cancel = "{\"ref\":2,\"cancel\":" + placed.get("order").get("id").asLong() + "}";
        send(cancel);
        assertThat(next().get("status").asInt()).isEqualTo(204);
        send(cancel);
        assertThat(next().get("status").asInt()).isEqualTo(404);
        assertThat(accounts.find(a.id()).orElseThrow().reservedCash()).isZero();
    }

    @Test
    void 답을_기다리지_않고_보내도_빠짐없이_보낸_순서대로_처리된다() throws Exception {
        long account = accounts.open(null).id();
        int count = 900;
        for (int i = 0; i < count; i++) send(order(i, account, "BUY", 10, 1));
        List<Long> refs = new ArrayList<>(), ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            JsonNode r = next();
            refs.add(r.get("ref").asLong());
            ids.add(r.get("order").get("id").asLong());
        }
        assertThat(refs).hasSize(count).isSorted().doesNotHaveDuplicates();
        assertThat(ids).isSorted();
    }

    @Test
    void 잘못된_요청에는_이유를_답하고_연결은_유지한다() throws Exception {
        long account = accounts.open(null).id();
        for (String bad : List.of("{", "null", "{\"ref\":1}", order(1, account, "BUY", 10, 0),
                "{\"ref\":1,\"order\":{\"accountId\":1,\"price\":1,\"quantity\":1}}")) {
            send(bad);
            assertThat(next().get("status").asInt()).as(bad).isEqualTo(400);
        }
        send(order(2, account, "SELL", 10, 1_000_000));
        JsonNode rejected = next();
        assertThat(rejected.get("status").asInt()).isEqualTo(422);
        assertThat(rejected.get("error").get("code").asText()).isEqualTo("INSUFFICIENT_SHARES");
        assertThat(session.isOpen()).isTrue();
    }

    @Test
    void 답을_읽지_않고_보내기만_하는_연결은_끊고_거래는_계속된다() throws Exception {
        long account = accounts.open(null).id();
        String text = order(1, account, "BUY", 10, 1);
        byte[] payload = text.getBytes();
        for (int round = 0; round < 3; round++) { // 막히는 시점이 매번 달라 여러 번 확인한다
            try (var raw = new Socket()) { // 아무것도 읽지 않는 클라이언트
                raw.setReceiveBufferSize(1024);
                raw.connect(new InetSocketAddress("localhost", port));
                var out = raw.getOutputStream();
                out.write(("GET /order-session HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Sec-WebSocket-Key: AAAAAAAAAAAAAAAAAAAAAA==\r\nSec-WebSocket-Version: 13\r\n\r\n").getBytes());
                Thread.sleep(300);
                byte[] frame = new byte[payload.length + 6]; // 마스크 값이 0인 텍스트 프레임
                frame[0] = (byte) 0x81;
                frame[1] = (byte) (0x80 | payload.length);
                System.arraycopy(payload, 0, frame, 6, payload.length);
                assertThat(payload.length).isLessThan(126);
                var writer = CompletableFuture.runAsync(() -> {
                    try {
                        while (true) out.write(frame);
                    } catch (IOException disconnected) { /* 서버가 끊었다 */ }
                });
                assertThat(writer).as("서버가 연결을 끊어야 함").succeedsWithin(15, SECONDS);
            }
        }
        send(order(7, accounts.open(null).id(), "BUY", 10, 1));
        assertThat(next().get("status").asInt()).isEqualTo(201);
    }
}
