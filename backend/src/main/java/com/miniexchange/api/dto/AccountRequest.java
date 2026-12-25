package com.miniexchange.api.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * @param name 계좌 이름. 비우면 자동으로 정한다. 글자·숫자·공백과 . _ - 만 받는다.
 *             DB가 저장하지 못하는 문자(NUL 등)가 저널에 들어가면 DB 반영이 거기서 영영 막히기 때문이다.
 */
public record AccountRequest(@Size(max = 60) @Pattern(regexp = "[\\p{L}\\p{N} ._-]*") String name) {}
