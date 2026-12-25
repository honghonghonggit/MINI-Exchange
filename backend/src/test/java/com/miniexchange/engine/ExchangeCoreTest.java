package com.miniexchange.engine;

import com.miniexchange.domain.OrderStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static com.miniexchange.engine.Commands.*;
import static org.assertj.core.api.Assertions.assertThat;

class ExchangeCoreTest {

    private static final long BUYER = 1, SELLER = 2;

    private ExchangeCore core;
    private long now = 1_000;

    @BeforeEach
    void setUp() {
        core = newCore(CoreState.empty());
        run(Command.openAccount("buyer", 1_000_000, 0));
        run(Command.openAccount("seller", 0, 100));
    }

    private static ExchangeCore newCore(CoreState state) {
        return new ExchangeCore(state, new VolatilityGuard(0.02, 300, 1_000_000));
    }

    private Outcome run(Command c) {
        Outcome o = core.apply(c.at(core.seq() + 1, now));
        assertThat(core.audit()).isEmpty();
        return o;
    }

    // --- 잔고 ---

    @Test
    void 체결되면_돈과_주식이_맞바뀐다() {
        run(sell(SELLER, 50_000, 10));
        Outcome o = run(buy(BUYER, 50_000, 10));

        assertThat(o.created().getStatus()).isEqualTo(OrderStatus.FILLED);
        assertThat(o.trades()).hasSize(1);
        assertThat(core.account(BUYER)).isEqualTo(new AccountState(BUYER, "buyer", 500_000, 0, 10, 0));
        assertThat(core.account(SELLER)).isEqualTo(new AccountState(SELLER, "seller", 500_000, 0, 90, 0));
    }

    @Test
    void 미체결_주문은_잔고를_묶고_취소하면_풀린다() {
        long id = run(buy(BUYER, 40_000, 20)).created().getId();
        assertThat(core.account(BUYER).availableCash()).isEqualTo(200_000);

        Outcome second = run(buy(BUYER, 40_000, 6)); // 가진 돈은 100만이지만 쓸 수 있는 돈은 20만
        assertThat(second.reject()).isEqualTo(RejectReason.INSUFFICIENT_CASH);
        assertThat(second.created().getStatus()).isEqualTo(OrderStatus.REJECTED);

        run(Command.cancel(id));
        assertThat(core.account(BUYER).availableCash()).isEqualTo(1_000_000);
        assertThat(run(Command.cancel(id)).reject()).isEqualTo(RejectReason.ORDER_NOT_OPEN);
    }

    @Test
    void 지정가보다_싸게_사면_차액이_풀린다() {
        run(sell(SELLER, 40_000, 5));
        run(buy(BUYER, 50_000, 10)); // 5주는 40,000에 체결, 5주는 50,000에 대기

        AccountState buyer = core.account(BUYER);
        assertThat(buyer.cash()).isEqualTo(800_000);
        assertThat(buyer.reservedCash()).isEqualTo(250_000);
    }

    @Test
    void 가진_주식보다_많이_팔_수_없다() {
        run(sell(SELLER, 50_000, 60));
        assertThat(run(sell(SELLER, 50_000, 41)).reject()).isEqualTo(RejectReason.INSUFFICIENT_SHARES);
        assertThat(run(sell(SELLER, 50_000, 40)).rejected()).isFalse();
    }

    @Test
    void 시장가_매수는_실제로_치를_금액으로_확인한다() {
        run(sell(SELLER, 50_000, 10));
        run(sell(SELLER, 60_000, 10));
        assertThat(run(marketBuy(BUYER, 19)).reject()).isEqualTo(RejectReason.INSUFFICIENT_CASH); // 104만 필요
        Outcome o = run(marketBuy(BUYER, 18));                                                     // 98만 필요
        assertThat(o.rejected()).isFalse();
        assertThat(core.account(BUYER).cash()).isEqualTo(20_000);
    }

    @Test
    void 시장가_잔량은_취소되고_묶인_주식이_풀린다() {
        run(buy(BUYER, 50_000, 3));
        Outcome o = run(marketSell(SELLER, 10));
        assertThat(o.created().getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(o.created().getRemainingQuantity()).isEqualTo(7);
        assertThat(core.account(SELLER).reservedShares()).isZero();
    }

    @Test
    void 자기_주문끼리_체결돼도_잔고는_그대로다() {
        run(buy(BUYER, 50_000, 5));
        run(sell(SELLER, 50_000, 5));
        AccountState before = core.account(BUYER);
        run(sell(BUYER, 51_000, 5));
        assertThat(run(buy(BUYER, 51_000, 5)).trades()).hasSize(1);
        assertThat(core.account(BUYER)).isEqualTo(before);
    }

    @Test
    void 없는_계좌와_범위를_벗어난_주문은_거절한다() {
        assertThat(run(buy(99, 50_000, 1)).reject()).isEqualTo(RejectReason.UNKNOWN_ACCOUNT);
        assertThat(run(buy(BUYER, 0, 1)).reject()).isEqualTo(RejectReason.INVALID_ORDER);
        assertThat(run(buy(BUYER, Long.MAX_VALUE, 2)).reject()).isEqualTo(RejectReason.INVALID_ORDER);
        assertThat(run(Command.openAccount("buyer", 1, 1)).reject()).isEqualTo(RejectReason.DUPLICATE_ACCOUNT);
    }

    // --- VI ---

    @Test
    void 급변동이면_정지하고_해제되면_쌓인_주문을_일괄_체결한다() {
        run(Command.openAccount("rich", 100_000_000, 1_000));
        run(sell(3, 50_000, 5));
        run(buy(3, 50_000, 5)); // 기준가 50,000
        run(sell(3, 53_000, 5));
        Outcome trigger = run(buy(3, 53_000, 5));
        assertThat(trigger.vi().halted()).isTrue();

        run(sell(3, 53_000, 5));
        assertThat(run(buy(3, 53_000, 5)).trades()).isEmpty();
        assertThat(run(marketBuy(3, 1)).reject()).isEqualTo(RejectReason.TRADING_HALTED);

        assertThat(core.viReleaseDue(now + 299)).isFalse();
        assertThat(core.viReleaseDue(now + 300)).isTrue();
        now += 300;
        Outcome released = run(Command.viRelease());
        assertThat(released.vi().halted()).isFalse();
        assertThat(released.trades()).hasSize(1);
        assertThat(released.trades().get(0).price()).isEqualTo(53_000);
    }

    @Test
    void 일괄_체결_뒤_남은_잔량은_시간_우선순위를_잃지_않는다() {
        run(Command.openAccount("rich", 100_000_000, 1_000));
        run(sell(3, 50_000, 1));
        run(buy(3, 50_000, 1));
        run(sell(3, 53_000, 1));
        run(buy(3, 53_000, 1)); // 정지
        long first = run(buy(3, 53_000, 10)).created().getId();
        run(buy(3, 53_000, 10));
        run(sell(3, 53_000, 4));
        now += 300;
        run(Command.viRelease()); // first가 4주 체결되고 6주 남음

        assertThat(run(sell(3, 53_000, 1)).trades().get(0).buyOrderId()).isEqualTo(first);
    }

    // --- 결정성 ---

    /** 매 명령 뒤에 돈·주식 총량과 묶인 잔고를 검사하고, 중간 상태에서 이어 돌려도 끝이 같은지 본다. */
    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4, 5})
    void 무작위_명령에서_잔고가_항상_맞고_어디서_되살려도_결과가_같다(long seed) {
        core = newCore(CoreState.empty());
        List<Command> log = new ArrayList<>();
        List<CoreState> states = new ArrayList<>();
        int rejected = 0, traded = 0, halted = 0;
        for (Command draft : Commands.random(seed, 5_000)) {
            now += seed * 3;
            if (core.viReleaseDue(now)) {
                log.add(Command.viRelease().at(core.seq() + 1, now));
                core.apply(log.get(log.size() - 1));
                states.add(core.state());
            }
            Command c = draft.at(core.seq() + 1, now);
            log.add(c);
            Outcome o = core.apply(c);
            assertThat(core.audit()).as("명령 %s 뒤", c).isEmpty();
            states.add(core.state());
            if (o.rejected()) rejected++;
            traded += o.trades().size();
            if (o.vi() != null && o.vi().halted()) halted++;
        }
        // 검사할 거리가 실제로 있었는지 확인한다
        assertThat(rejected).isPositive();
        assertThat(traded).isGreaterThan(100);
        assertThat(halted).isPositive();

        for (int from = 0; from < states.size(); from += 487) {
            ExchangeCore resumed = newCore(states.get(from));
            for (Command c : log.subList(from + 1, log.size())) resumed.apply(c);
            assertThat(resumed.state()).isEqualTo(core.state());
        }
    }
}
