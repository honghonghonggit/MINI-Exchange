package com.miniexchange.repository;

import com.miniexchange.domain.EventLog;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface EventLogRepository extends JpaRepository<EventLog, Long> {
    List<EventLog> findTop100ByOrderByIdDesc();

    /** 보존정책용: 현재 최대 id (없으면 null). */
    @Query("SELECT MAX(e.id) FROM EventLog e")
    Long maxId();

    /** 보존정책용: 현재 최소 id (없으면 null). */
    @Query("SELECT MIN(e.id) FROM EventLog e")
    Long minId();

    /** 보존정책용: 임계 id 미만(오래된) 이벤트 삭제. */
    @Transactional
    @Modifying
    @Query("DELETE FROM EventLog e WHERE e.id < :minId")
    int deleteByIdLessThan(@Param("minId") long minId);
}
