package com.hihops.hops.global.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

/** 개별 문자열 검증과 별도로 이미지 단독 메시지의 첨부 존재를 확인한다. */
public class AttachedUserContentValidator implements ConstraintValidator<UserContent, AttachedUserContent> {
    @Override
    public boolean isValid(AttachedUserContent value, ConstraintValidatorContext context) {
        if (value == null || value.content() == null || !value.content().isEmpty()
                || (value.attachmentIds() != null && !value.attachmentIds().isEmpty())) return true;
        context.disableDefaultConstraintViolation();
        context.buildConstraintViolationWithTemplate("내용 또는 이미지를 첨부해 주세요.")
                .addPropertyNode("content").addConstraintViolation();
        return false;
    }
}
