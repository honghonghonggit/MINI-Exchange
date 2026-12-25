package com.miniexchange.api.dto;

import com.miniexchange.domain.OrderSide;
import com.miniexchange.domain.OrderType;
import com.miniexchange.engine.ExchangeCore;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

// 상한은 금액 계산이 long을 넘지 않게 하는 값이다.
public record OrderRequest(
        @NotNull Long accountId,
        @NotNull OrderSide side,
        @NotNull OrderType type,
        @Min(0) @Max(ExchangeCore.MAX_PRICE) long price,     // MARKET 주문은 0 허용
        @Min(1) @Max(ExchangeCore.MAX_QUANTITY) long quantity
) {}
