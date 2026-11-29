package com.hihops.hops.global.validation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

/**
 * 사용자가 입력한 본문 (DATA_TYPES 신규 절 UserContent). 문의 생성·메시지 전송·정정에 쓴다.
 *
 * <p>1~4,000 Unicode 코드 포인트이고, 단독 surrogate와 공백만 있는 입력은 거부한다. 원문은 자르거나 trim하지 않고 그대로 저장한다.
 * null은 통과시키므로 필수 값이면 {@code @NotNull}을 함께 붙인다. 위반하면 fieldErrors의 code는 "UserContent"다.
 * 첨부 입력 클래스에는 같은 제약을 붙여 빈 본문과 첨부 존재를 함께 검사한다. 해당 필드는 allowEmpty=true로 둔다.
 * 메시지 정정의 빈 본문은 저장 거래에서 기존 첨부를 조회해 별도로 검사한다.
 */
@Documented
@Constraint(validatedBy = {UserContentValidator.class, AttachedUserContentValidator.class})
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface UserContent {

    String message() default "1~4,000자의 내용을 입력해 주세요.";

    /** 첨부 여부를 별도 검증하는 메시지에만 사용한다. 공백만인 문자열은 여전히 거부한다. */
    boolean allowEmpty() default false;

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
