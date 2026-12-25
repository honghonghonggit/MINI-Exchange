package com.miniexchange.engine;

/** 접수하지 못한 명령. 저널에 들어가기 전에 거절됐으므로 처리되지 않은 것이 확실하다. */
public class EngineUnavailableException extends RuntimeException {

    private final boolean overloaded;

    private EngineUnavailableException(String message, boolean overloaded) {
        super(message, null, false, false); // 과부하 때 대량으로 생기므로 스택 추적은 만들지 않는다
        this.overloaded = overloaded;
    }

    static EngineUnavailableException overloaded(String why) {
        return new EngineUnavailableException("주문이 몰려 접수하지 못했습니다: " + why, true);
    }

    static EngineUnavailableException stopped(String why) {
        return new EngineUnavailableException("거래소가 주문을 받지 않는 상태입니다: " + why, false);
    }

    /** true면 잠시 뒤 다시 시도할 만하다 */
    public boolean overloaded() { return overloaded; }
}
