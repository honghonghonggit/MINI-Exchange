package com.miniexchange.domain;

import jakarta.persistence.*;
import lombok.*;

/**
 * DB에 어디까지 반영됐는지와, 호가창·잔고 외에 코어를 되살리는 데 필요한 값. 항상 한 행(id=1).
 * 주문·체결·잔고와 같은 트랜잭션에서 갱신되므로, 이 행의 lastSeq 시점으로 DB 전체가 일관된다.
 */
@Entity
@Table(name = "engine_state")
@Getter
@Setter
@NoArgsConstructor
public class EngineState {

    @Id
    private Integer id;

    @Column(nullable = false)
    private long lastSeq;
    @Column(nullable = false)
    private long lastTs;

    /** 서버가 뜰 때마다 1씩 증가. 이전 서버가 뒤늦게 쓰는 것을 막는 번호. */
    @Column(nullable = false)
    private long epoch;
    /** 마지막으로 DB를 맡은 서버의 저널 식별자 */
    private String owner;

    @Column(nullable = false)
    private long nextOrderId;
    @Column(nullable = false)
    private long nextTradeId;
    @Column(nullable = false)
    private long nextAccountId;
    @Column(nullable = false)
    private long lastTradePrice;
    @Column(nullable = false)
    private long issuedCash;
    @Column(nullable = false)
    private long issuedShares;

    @Column(nullable = false)
    private long viReference;
    @Column(nullable = false)
    private long viReferenceTs;
    @Column(nullable = false)
    private boolean viHalted;
    @Column(nullable = false)
    private long viHaltUntil;
}
