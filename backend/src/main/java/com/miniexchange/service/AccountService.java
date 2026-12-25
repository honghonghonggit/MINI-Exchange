package com.miniexchange.service;

import com.miniexchange.config.ExchangeProperties;
import com.miniexchange.engine.*;
import com.miniexchange.repository.AccountRepository;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

@Service
public class AccountService {

    private final MatchingEngine engine;
    private final AccountRepository repository;
    private final ExchangeProperties properties;

    public AccountService(MatchingEngine engine, AccountRepository repository, ExchangeProperties properties) {
        this.engine = engine;
        this.repository = repository;
        this.properties = properties;
    }

    /** 가상 현금과 주식을 가진 새 계좌. 지급액은 요청이 아니라 설정이 정한다. */
    public AccountState open(String name) {
        if (repository.count() >= properties.maxAccounts()) throw new TooManyAccountsException();
        String actual = name == null || name.isBlank() ? "ACC-" + UUID.randomUUID() : name;
        Outcome o = OrderService.await(engine.submit(
                Command.openAccount(actual, properties.initialCash(), properties.initialShares())));
        if (o.rejected()) throw new OrderService.RejectedException(o.reject());
        return o.account();
    }

    /** 같은 이름의 계좌가 있으면 그대로 돌려준다(시뮬레이터가 재시작 뒤에도 같은 계좌를 쓰도록). */
    public AccountState openOrGet(String name, long cash, long shares) {
        return OrderService.await(engine.submit(Command.openAccount(name, cash, shares))).account();
    }

    /** 매칭 스레드에서 읽으므로, 방금 응답받은 주문까지 반영된 잔고를 본다. */
    public Optional<AccountState> find(long id) {
        return OrderService.await(engine.query(core -> Optional.ofNullable(core.account(id))));
    }

    public static class TooManyAccountsException extends RuntimeException {
        TooManyAccountsException() { super("만들 수 있는 계좌 수를 넘었습니다"); }
    }
}
