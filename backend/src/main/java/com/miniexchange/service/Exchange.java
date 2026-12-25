package com.miniexchange.service;

import com.miniexchange.engine.*;
import com.miniexchange.journal.Journal;
import com.miniexchange.journal.Journal.Segment;
import com.miniexchange.projection.ProjectionStore;
import com.miniexchange.projection.ProjectionStore.Bootstrap;
import com.miniexchange.projection.Projector;
import com.miniexchange.ws.MarketDataPublisher;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.List;
import java.util.function.Supplier;

/**
 * 저널, 코어, DB 반영을 묶어 켜고 끈다.
 *
 * 복구 순서: DB에 반영된 마지막 상태(N번째 명령까지)를 읽고, 저널에서 N+1번째부터 이어 재생한다.
 * 재생 결과는 DB 반영 큐로도 들어가므로 DB도 함께 따라잡는다.
 */
@Slf4j
public class Exchange {

    private final Journal journal;
    private final Projector projector;
    private final MatchingEngine engine;
    private final CoreState recovered;

    public Exchange(Journal journal, ProjectionStore store, MarketDataPublisher marketData,
                    Supplier<VolatilityGuard> guard, MatchingEngine.Limits limits) throws IOException {
        this.journal = journal;
        Bootstrap db = store.takeOver(journal.owner());
        long dbSeq = db.state().seq();
        this.projector = new Projector(store, db.epoch(), dbSeq, this::onFenced);

        // DB를 마지막으로 맡은 것이 이 저널이 아니면, 저널의 꼬리는 그 뒤로 갈라진 과거다.
        boolean mine = journal.owner().equals(db.previousOwner()) || (db.previousOwner() == null && dbSeq == 0);
        if (!mine && !journal.segments().isEmpty()) {
            log.error("다른 서버가 DB를 이어받은 적이 있어 이 저널은 재생하지 않고 보관: {}", journal.archive());
        }

        ExchangeCore core = new ExchangeCore(db.state(), guard.get());
        replayTail(core);
        this.recovered = core.state();
        log.info("복구 완료: DB {}번 + 저널 {}건 → 계좌 {}개, 미체결 {}건",
                dbSeq, core.seq() - dbSeq, recovered.accounts().size(), recovered.openOrders().size());

        journal.startSegment(recovered);
        this.engine = new MatchingEngine(core, journal, new MatchingEngine.Downstream(outcome -> {
            projector.offer(outcome);
            marketData.offer(outcome);
        }, projector::lag, projector::projectedSeq), limits);
        projector.start();
        engine.start();
    }

    private void replayTail(ExchangeCore core) throws IOException {
        List<Segment> segments = journal.segments();
        for (int i = 0; i < segments.size(); i++) {
            boolean alreadyInDb = i + 1 < segments.size() && segments.get(i + 1).firstSeq() <= core.seq() + 1;
            if (alreadyInDb) continue;
            if (segments.get(i).firstSeq() > core.seq() + 1) {
                throw new IOException("저널이 이어지지 않아 시작을 멈춥니다. 필요한 명령 " + (core.seq() + 1)
                        + "번, 남은 저널은 " + segments.get(i).firstSeq() + "번부터. DB나 저널 폴더가 바뀌었는지 확인하세요");
            }
            Journal.read(segments.get(i), c -> {
                if (c.seq() > core.seq()) projector.offer(core.apply(c));
            });
        }
    }

    private void onFenced(String why) {
        engine.halt(why);
    }

    public MatchingEngine engine()   { return engine; }
    public Projector projector()     { return projector; }
    public Journal journal()         { return journal; }
    /** 시작할 때 되살린 상태 */
    public CoreState recovered()     { return recovered; }

    /** 접수 중단 → 처리 중인 명령 마무리 → DB 반영 마무리 → 저널 닫기 */
    public void close() throws Exception {
        engine.stop();
        projector.stop(20_000);
        journal.close();
    }
}
