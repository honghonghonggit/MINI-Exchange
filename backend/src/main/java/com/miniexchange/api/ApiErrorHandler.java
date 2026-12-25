package com.miniexchange.api;

import com.miniexchange.engine.EngineUnavailableException;
import com.miniexchange.service.AccountService;
import com.miniexchange.service.OrderService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 주문을 낸 쪽이 다음에 할 일을 알 수 있도록 실패를 셋으로 나눠 답한다.
 *   422: 규칙에 따라 거절됨 → 주문을 고쳐야 한다
 *   503: 접수하지 못했고 처리되지 않은 것이 확실함 → 다시 보내도 된다
 *   504: 처리 여부를 모름 → 다시 보내기 전에 확인해야 한다
 */
@RestControllerAdvice
public class ApiErrorHandler {

    public record ApiError(String code, String message) {}

    @ExceptionHandler
    public ResponseEntity<ApiError> rejected(OrderService.RejectedException e) {
        return ResponseEntity.unprocessableEntity().body(new ApiError(e.reason().name(), e.getMessage()));
    }

    @ExceptionHandler
    public ResponseEntity<ApiError> tooManyAccounts(AccountService.TooManyAccountsException e) {
        return ResponseEntity.unprocessableEntity().body(new ApiError("TOO_MANY_ACCOUNTS", e.getMessage()));
    }

    @ExceptionHandler
    public ResponseEntity<ApiError> unavailable(EngineUnavailableException e) {
        var response = ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE);
        if (e.overloaded()) response.header(HttpHeaders.RETRY_AFTER, "1");
        return response.body(new ApiError(e.overloaded() ? "OVERLOADED" : "NOT_ACCEPTING", e.getMessage()));
    }

    @ExceptionHandler
    public ResponseEntity<ApiError> unknown(OrderService.UnknownResultException e) {
        return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).body(new ApiError("RESULT_UNKNOWN", e.getMessage()));
    }
}
