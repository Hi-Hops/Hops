package com.hihops.hops.image.client.ocr;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;

import org.junit.jupiter.api.Test;

class NativeRuntimeRequirementsTest {
    @Test
    void 구형_JDK가_먼저_로드한_Cpp_런타임은_OCR_호출_전에_거부한다() {
        assertThatThrownBy(() -> NativeRuntimeRequirements.requireVersion(14, 36))
                .isInstanceOf(IOException.class).hasMessageContaining("최신 JDK 21");
        assertThatCode(() -> NativeRuntimeRequirements.requireVersion(14, 40)).doesNotThrowAnyException();
        assertThatCode(() -> NativeRuntimeRequirements.requireVersion(14, 50)).doesNotThrowAnyException();
    }
}
