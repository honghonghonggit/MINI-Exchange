package com.miniexchange.api.dto;

/**
 * 저널 리플레이 결과.
 *
 * @param inputEvents            재생한 명령 수(주문, 취소, 계좌 개설, VI 해제)
 * @param regeneratedExecutions  재구성된 체결 건수
 * @param regeneratedQuantity    재구성된 체결 총량
 * @param recordedExecutions     DB에 저장된 체결 건수
 * @param recordedQuantity       DB에 저장된 체결 총량
 * @param matched                체결 하나하나와 최종 잔고·호가창이 모두 DB와 일치하는가
 * @param finalBidLevels         재구성 후 남은 매수 호가 레벨 수
 * @param finalAskLevels         재구성 후 남은 매도 호가 레벨 수
 * @param viHalts                재생 구간에서 VI가 발동한 횟수
 */
public record ReplayResult(
        int inputEvents,
        int regeneratedExecutions,
        long regeneratedQuantity,
        int recordedExecutions,
        long recordedQuantity,
        boolean matched,
        int finalBidLevels,
        int finalAskLevels,
        int viHalts
) {}
