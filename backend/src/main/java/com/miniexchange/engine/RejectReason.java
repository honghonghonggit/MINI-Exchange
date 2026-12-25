package com.miniexchange.engine;

public enum RejectReason {
    INVALID_ORDER("가격이나 수량이 허용 범위를 벗어났습니다"),
    UNKNOWN_ACCOUNT("계좌가 없습니다"),
    DUPLICATE_ACCOUNT("이미 있는 계좌 이름입니다"),
    INSUFFICIENT_CASH("주문 가능 금액이 부족합니다"),
    INSUFFICIENT_SHARES("주문 가능 수량이 부족합니다"),
    TRADING_HALTED("거래 정지 중에는 시장가 주문을 받지 않습니다"),
    ORDER_NOT_OPEN("미체결 상태인 주문이 없습니다");

    private final String message;

    RejectReason(String message) { this.message = message; }

    public String message() { return message; }
}
