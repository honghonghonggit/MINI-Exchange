package com.miniexchange.engine;

/** 확정된 체결 한 건(불변). */
public record Trade(long id, long price, long quantity,
                    long buyOrderId, long sellOrderId, long buyAccountId, long sellAccountId) {}
