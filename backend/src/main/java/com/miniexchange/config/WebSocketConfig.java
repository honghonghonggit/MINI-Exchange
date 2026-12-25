package com.miniexchange.config;

import com.miniexchange.ws.OrderSessionHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

/**
 * STOMP over WebSocket 설정.
 * - /ws 엔드포인트 (SockJS 폴백 포함)
 * - /topic/** : 서버 → 클라이언트 브로드캐스트 (Simple 인메모리 브로커)
 * - /app/** : 클라이언트 → 서버 메시지 prefix (Phase 2에서 사용 예정)
 */
@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    @Override
    public void configureMessageBroker(MessageBrokerRegistry registry) {
        registry.enableSimpleBroker("/topic");
        registry.setApplicationDestinationPrefixes("/app");
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        registry.addEndpoint("/ws")
                .setAllowedOriginPatterns("*")
                .withSockJS();
    }

    /** 주문 전용 연결. 주문마다 HTTP 요청을 새로 처리하는 비용을 없앤다. 시세용 STOMP와는 별개다. */
    @Configuration
    @EnableWebSocket
    @RequiredArgsConstructor
    static class OrderSessionConfig implements WebSocketConfigurer {
        private final OrderSessionHandler handler;

        @Override
        public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
            registry.addHandler(handler, "/order-session").setAllowedOriginPatterns("*");
        }
    }
}
