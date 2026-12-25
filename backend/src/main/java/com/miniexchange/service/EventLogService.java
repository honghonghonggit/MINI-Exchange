package com.miniexchange.service;

import com.miniexchange.api.dto.EventLogResponse;
import com.miniexchange.repository.EventLogRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** 이벤트 로그 조회. 기록은 주문·체결과 같은 트랜잭션에서 ProjectionStore가 한다. */
@Service
@RequiredArgsConstructor
public class EventLogService {

    private final EventLogRepository eventLogRepository;

    /** 최근 이벤트 로그 조회 (최대 100건, 최신순) */
    @Transactional(readOnly = true)
    public List<EventLogResponse> getRecentEvents() {
        return eventLogRepository.findTop100ByOrderByIdDesc()
                .stream()
                .map(EventLogResponse::from)
                .toList();
    }
}
