package com.miniexchange.domain;

import jakarta.persistence.*;
import lombok.*;

/** 계좌 잔고. 원본은 매칭 코어의 메모리와 저널이고, 이 테이블은 조회와 재시작용 사본이다. */
@Entity
@Table(name = "accounts")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class Account {

    @Id
    private Long id;

    @Column(nullable = false, unique = true)
    private String name;

    /** 묶인 금액을 포함한 전체 현금 */
    @Column(nullable = false)
    private long cash;

    @Column(nullable = false)
    private long reservedCash;

    /** 묶인 수량을 포함한 전체 주식 */
    @Column(nullable = false)
    private long shares;

    @Column(nullable = false)
    private long reservedShares;
}
