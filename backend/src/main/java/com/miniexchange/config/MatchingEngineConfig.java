package com.miniexchange.config;

import com.miniexchange.engine.MatchingEngine;
import com.miniexchange.engine.VolatilityGuard;
import com.miniexchange.journal.Journal;
import com.miniexchange.projection.ProjectionStore;
import com.miniexchange.service.Exchange;
import com.miniexchange.ws.MarketDataPublisher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** 거래소 조립. 복구가 끝난 뒤에야 엔진 빈이 생기므로, 그 전에는 주문을 받을 수 없다. */
@Slf4j
@Configuration
@EnableScheduling
@EnableConfigurationProperties(ExchangeProperties.class)
public class MatchingEngineConfig {

    /**
     * VI: 기준가 ±2.5% 이탈 체결 시 5초 정지, 기준가는 8초 간격 느린 앵커.
     * 이 값이 바뀌면 바뀌기 전 저널의 재생 결과가 달라진다. 정상 종료하면 DB 반영이 끝나 있어 복구에는 영향이 없다.
     */
    public static VolatilityGuard newGuard() {
        return new VolatilityGuard(0.025, 5_000, 8_000);
    }

    @Bean(destroyMethod = "close")
    public Exchange exchange(ExchangeProperties p, ProjectionStore store, MarketDataPublisher marketData) throws IOException {
        Path dir = p.journalDir().isBlank() ? Files.createTempDirectory("mini-exchange-journal") : Path.of(p.journalDir());
        log.info("저널 폴더: {}", dir.toAbsolutePath());
        Journal journal = new Journal(dir);
        try {
            return new Exchange(journal, store, marketData, MatchingEngineConfig::newGuard,
                    new MatchingEngine.Limits(p.queueCapacity(), p.maxLag(), p.segmentRecords(), p.keepSegments()));
        } catch (IOException | RuntimeException e) {
            journal.close();
            throw e;
        }
    }

    /** 종료 순서는 Exchange가 관리하므로 스프링이 엔진을 따로 끄지 않게 한다. */
    @Bean(destroyMethod = "")
    public MatchingEngine matchingEngine(Exchange exchange) {
        return exchange.engine();
    }

    @Configuration
    static class MarketDataSchedule {
        private final ObjectProvider<MatchingEngine> engine;
        private final MarketDataPublisher publisher;

        MarketDataSchedule(ObjectProvider<MatchingEngine> engine, MarketDataPublisher publisher) {
            this.engine = engine;
            this.publisher = publisher;
        }

        @Scheduled(fixedDelay = 100)
        void flush() {
            engine.ifAvailable(e -> publisher.flush(e.snapshot()));
        }
    }
}
