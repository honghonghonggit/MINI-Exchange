package com.miniexchange.api;

import com.miniexchange.engine.MatchingEngine;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 프로세스가 살아 있는지가 아니라 주문을 받을 수 있는지를 답한다. 매칭이 멈췄는데 정상으로 보이는 일을 막는다. */
@RestController
@RequiredArgsConstructor
public class HealthController {

    private final MatchingEngine engine;

    @GetMapping("/health")
    public ResponseEntity<Map<String, String>> health() {
        return engine.accepting()
                ? ResponseEntity.ok(Map.of("status", "UP"))
                : ResponseEntity.status(503).body(Map.of("status", "DOWN", "reason", engine.stopReason()));
    }
}
