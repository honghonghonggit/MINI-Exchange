package com.miniexchange.api.dto;

/**
 * @param accepting       주문을 받는 중인가
 * @param queueDepth      처리를 기다리는 명령 수
 * @param projectionLag   처리됐지만 아직 DB에 없는 명령 수
 * @param overloadedCount 몰려서 거절한 누적 요청 수
 * @param lastAuditAt     잔고 검사를 마지막으로 통과한 시각(epoch ms)
 */
public record MetricsResponse(
        double lastLatencyUs,
        double avgLatencyUs,
        double tps,
        int openOrderCount,
        boolean accepting,
        int queueDepth,
        long projectionLag,
        long overloadedCount,
        long lastAuditAt
) {}
