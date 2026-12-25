package com.miniexchange.api.dto;

import com.miniexchange.engine.AccountState;

/** cash와 shares는 미체결 주문에 묶인 몫을 포함한 전체, available은 지금 주문에 쓸 수 있는 몫 */
public record AccountResponse(long id, String name, long cash, long availableCash, long shares, long availableShares) {
    public static AccountResponse from(AccountState a) {
        return new AccountResponse(a.id(), a.name(), a.cash(), a.availableCash(), a.shares(), a.availableShares());
    }
}
