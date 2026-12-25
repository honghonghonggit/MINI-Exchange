package com.miniexchange.ws;

import com.miniexchange.api.dto.TradeResponse;
import com.miniexchange.engine.CoreState;
import com.miniexchange.engine.OrderBookSnapshot;
import com.miniexchange.engine.Outcome;
import com.miniexchange.engine.Trade;
import com.miniexchange.engine.ViState;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 화면으로 가는 시세(호가, 체결, VI)를 일정 간격으로 모아 보낸다.
 *
 * 설계 결정:
 *   - 매칭 스레드는 여기에 적어 두기만 한다. 받는 쪽이 느려도 체결에 영향이 없다.
 *   - 호가는 마지막 모습만 의미가 있어 간격마다 한 번만 보낸다. 주문이 초당 수천 건이어도 화면 전송은 초당 10번이다.
 *   - 체결도 화면이 보여 주는 개수만큼만 남긴다. 빠짐없는 기록은 executions 테이블에 있다.
 */
@Component
public class MarketDataPublisher {

    private static final int MAX_TRADES = 50; // 화면의 체결 목록 길이

    private final SimpMessagingTemplate messaging;

    private final ArrayList<TradeResponse> trades = new ArrayList<>();
    private ViState vi;
    private OrderBookSnapshot lastSent;

    public MarketDataPublisher(SimpMessagingTemplate messaging) {
        this.messaging = messaging;
    }

    /** 매칭 스레드가 부른다. */
    public void offer(Outcome outcome) {
        if (outcome.trades().isEmpty() && outcome.vi() == null) return;
        synchronized (trades) {
            for (Trade t : outcome.trades()) {
                trades.add(new TradeResponse(t.id(), t.price(), t.quantity(), CoreState.toTime(outcome.scalars().ts())));
            }
            if (trades.size() > MAX_TRADES * 2) trades.subList(0, trades.size() - MAX_TRADES).clear();
            if (outcome.vi() != null) vi = outcome.vi();
        }
    }

    /** 스케줄러가 일정 간격으로 부른다. */
    public void flush(OrderBookSnapshot snapshot) {
        List<TradeResponse> newTrades;
        ViState newVi;
        synchronized (trades) {
            newTrades = List.copyOf(trades.subList(Math.max(0, trades.size() - MAX_TRADES), trades.size()));
            newVi = vi;
            trades.clear();
            vi = null;
        }
        if (snapshot != lastSent) { // 엔진은 바뀌었을 때만 새 객체를 만든다
            messaging.convertAndSend("/topic/orderbook", snapshot);
            lastSent = snapshot;
        }
        if (!newTrades.isEmpty()) messaging.convertAndSend("/topic/trades", newTrades);
        if (newVi != null) messaging.convertAndSend("/topic/vi", newVi);
    }
}
