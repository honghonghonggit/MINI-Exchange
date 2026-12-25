package com.miniexchange.integration;

import com.miniexchange.api.dto.ReplayResult;
import com.miniexchange.domain.OrderSide;
import com.miniexchange.domain.OrderType;
import com.miniexchange.service.AccountService;
import com.miniexchange.service.Exchange;
import com.miniexchange.service.OrderService;
import com.miniexchange.service.ReplayService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static java.util.concurrent.TimeUnit.SECONDS;

/**
 * 통합 테스트: 실제 엔진으로 VI 정지·해제까지 일으킨 뒤 저널만으로 재구성하고,
 * 체결 하나하나와 최종 잔고·호가창이 DB와 일치하는지 확인한다.
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:replay;DB_CLOSE_DELAY=-1;MODE=PostgreSQL")
class ReplayIntegrationTest {

    @Autowired OrderService orderService;
    @Autowired AccountService accountService;
    @Autowired ReplayService replayService;
    @Autowired Exchange exchange;
    @Autowired JdbcTemplate jdbc;

    @Test
    void VI가_발동한_구간도_저널로_재구성하면_DB와_정확히_일치한다() {
        long seller = accountService.open("seller").id();
        long buyer = accountService.open("buyer").id();
        orderService.submitOrder(seller, OrderSide.SELL, OrderType.LIMIT, 50_000L, 5L);
        orderService.submitOrder(seller, OrderSide.SELL, OrderType.LIMIT, 50_100L, 5L);
        orderService.submitOrder(buyer, OrderSide.BUY, OrderType.LIMIT, 50_000L, 3L);   // 3
        orderService.submitOrder(buyer, OrderSide.BUY, OrderType.LIMIT, 50_100L, 7L);   // 2(@50000)+5(@50100)

        orderService.submitOrder(seller, OrderSide.SELL, OrderType.LIMIT, 53_000L, 1L);
        orderService.submitOrder(buyer, OrderSide.BUY, OrderType.MARKET, 0L, 1L);       // +6% → 정지
        orderService.submitOrder(seller, OrderSide.SELL, OrderType.LIMIT, 53_000L, 4L); // 정지 중 쌓임
        orderService.submitOrder(buyer, OrderSide.BUY, OrderType.LIMIT, 53_000L, 4L);

        // 5초 뒤 해제되며 쌓인 주문이 체결될 때까지
        await().atMost(10, SECONDS).until(() -> exchange.projector().lag() == 0
                && jdbc.queryForObject("SELECT count(*) FROM executions", Long.class) == 5);

        ReplayResult result = replayService.replay();
        assertThat(result.matched()).isTrue();
        assertThat(result.viHalts()).isEqualTo(1);
        assertThat(result.regeneratedExecutions()).isEqualTo(5);
        assertThat(result.regeneratedQuantity()).isEqualTo(15L);

        // 비교가 형식적이지 않은지: DB 값을 하나만 바꿔도 어긋남을 찾아야 한다
        jdbc.update("UPDATE accounts SET cash = cash + 1 WHERE id = ?", buyer);
        assertThat(replayService.replay().matched()).isFalse();
        jdbc.update("UPDATE accounts SET cash = cash - 1 WHERE id = ?", buyer);
        jdbc.update("UPDATE executions SET price = price + 1 WHERE id = 3");
        assertThat(replayService.replay().matched()).isFalse();
    }
}
