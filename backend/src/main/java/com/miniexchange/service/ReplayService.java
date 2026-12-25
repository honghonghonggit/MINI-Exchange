package com.miniexchange.service;

import com.miniexchange.api.dto.ReplayResult;
import com.miniexchange.config.MatchingEngineConfig;
import com.miniexchange.engine.CoreState;
import com.miniexchange.engine.ExchangeCore;
import com.miniexchange.engine.OrderBookSnapshot;
import com.miniexchange.engine.Trade;
import com.miniexchange.journal.Journal;
import com.miniexchange.journal.Journal.Segment;
import com.miniexchange.projection.ProjectionStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 저널 리플레이.
 * 설계 결정:
 *   - 저널 조각의 머리에 담긴 상태에서 시작해, 기록된 명령만으로 체결과 최종 상태를 다시 만든다.
 *     라이브 상태는 건드리지 않는다.
 *   - 재구성 결과를 DB에 저장된 체결 하나하나, 그리고 계좌 잔고·호가창 전체와 비교한다.
 *     둘은 서로 다른 경로로 만들어졌으므로 일치하면 저장 과정에 유실이나 왜곡이 없었다는 뜻이다.
 *   - 명령에 시각이 함께 기록돼 VI 정지·해제도 똑같이 재현된다.
 */
@Slf4j
@Service
public class ReplayService {

    private static final long MIN_COMMANDS = 5_000;

    private final Exchange exchange;
    private final ProjectionStore store;

    public ReplayService(Exchange exchange, ProjectionStore store) {
        this.exchange = exchange;
        this.store = store;
    }

    /** 동시에 여러 번 돌리면 메모리를 그만큼 쓰므로 한 번에 하나만 한다. */
    public synchronized ReplayResult replay() {
        return store.inSnapshot(db -> {
            try {
                return replayUpTo(db);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private ReplayResult replayUpTo(CoreState db) throws IOException {
        List<Segment> window = window(db.seq());
        if (window.isEmpty()) return new ReplayResult(0, 0, 0, 0, 0, true, 0, 0, 0);

        CoreState start = Journal.readHeader(window.get(0));
        ExchangeCore core = new ExchangeCore(start, MatchingEngineConfig.newGuard());
        List<Trade> regenerated = new ArrayList<>();
        int[] halts = {0};
        for (Segment s : window) {
            Journal.read(s, c -> {
                if (c.seq() > db.seq()) return; // 아직 DB에 없는 명령
                var outcome = core.apply(c);
                regenerated.addAll(outcome.trades());
                if (outcome.vi() != null && outcome.vi().halted()) halts[0]++;
            });
        }

        CoreState end = core.state();
        List<long[]> recorded = store.trades(start.scalars().nextTradeId(), db.scalars().nextTradeId());
        boolean matched = sameTrades(regenerated, recorded) && end.equals(db);
        OrderBookSnapshot book = core.bookSnapshot();
        long inputs = end.seq() - start.seq();
        log.info("리플레이: 명령 {}건 → 체결 {}건(저장 {}건), VI {}회, 일치={}",
                inputs, regenerated.size(), recorded.size(), halts[0], matched);
        return new ReplayResult((int) inputs,
                regenerated.size(), regenerated.stream().mapToLong(Trade::quantity).sum(),
                recorded.size(), recorded.stream().mapToLong(t -> t[2]).sum(),
                matched, book.bids().size(), book.asks().size(), halts[0]);
    }

    /** 끊김 없이 이어지는 최근 조각들. 너무 짧으면 보여 줄 것이 없으므로 앞 조각까지 넓힌다. */
    private List<Segment> window(long dbSeq) throws IOException {
        List<Segment> all = exchange.journal().segments().stream().filter(s -> s.firstSeq() <= dbSeq + 1).toList();
        int from = all.size() - 1;
        while (from > 0 && dbSeq - all.get(from).firstSeq() + 1 < MIN_COMMANDS
                && endsAt(all.get(from - 1), all.get(from).firstSeq() - 1)) from--;
        return from < 0 ? List.of() : all.subList(from, all.size());
    }

    private static boolean endsAt(Segment s, long seq) throws IOException {
        long[] last = {s.firstSeq() - 1};
        Journal.read(s, c -> last[0] = c.seq());
        return last[0] == seq;
    }

    private static boolean sameTrades(List<Trade> a, List<long[]> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            Trade t = a.get(i);
            long[] r = b.get(i);
            if (t.id() != r[0] || t.price() != r[1] || t.quantity() != r[2]
                    || t.buyOrderId() != r[3] || t.sellOrderId() != r[4]) return false;
        }
        return true;
    }
}
