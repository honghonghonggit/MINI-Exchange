package com.miniexchange.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param journalDir      저널 폴더. 비우면 임시 폴더를 쓴다(DB도 메모리인 로컬 실행·테스트용)
 * @param queueCapacity   처리를 기다릴 수 있는 명령 수
 * @param maxLag          DB 반영이 이만큼 밀리면 새 주문을 거절
 * @param segmentRecords  저널 조각 하나에 담을 명령 수
 * @param keepSegments    리플레이용으로 남길 저널 조각 수
 * @param maxAccounts     만들 수 있는 계좌 수
 * @param initialCash     새 계좌에 주는 가상 현금
 * @param initialShares   새 계좌에 주는 가상 주식
 */
@ConfigurationProperties("exchange")
public record ExchangeProperties(
        @DefaultValue("") String journalDir,
        @DefaultValue("10000") int queueCapacity,
        @DefaultValue("50000") long maxLag,
        @DefaultValue("50000") long segmentRecords,
        @DefaultValue("3") int keepSegments,
        @DefaultValue("10000") int maxAccounts,
        @DefaultValue("100000000") long initialCash,
        @DefaultValue("1000") long initialShares
) {}
