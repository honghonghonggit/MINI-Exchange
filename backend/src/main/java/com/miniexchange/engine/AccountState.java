package com.miniexchange.engine;

/** 어느 시점의 잔고(불변). cash와 shares는 주문에 묶인 몫을 포함한다. */
public record AccountState(long id, String name, long cash, long reservedCash, long shares, long reservedShares) {
    public long availableCash()   { return cash - reservedCash; }
    public long availableShares() { return shares - reservedShares; }
}
