package com.hihops.hops.image.client.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import com.hihops.hops.image.processing.ocr.OcrTsvParser;
import com.hihops.hops.image.service.port.OcrEngine;

import com.sun.jna.Memory;

class Tess4jNativeOutputTest {
    @Test
    void 네이티브_문자열을_기존_파서가_읽는_헤더가_있는_TSV로_반환한다() throws Exception {
        byte[] row = "5\t1\t1\t1\t1\t1\t1\t2\t3\t4\t90\t합성\n".getBytes(StandardCharsets.UTF_8);
        try (var text = new Memory(row.length + 1)) {
            text.write(0, row, 0, row.length); text.setByte(row.length, (byte) 0);
            var words = OcrTsvParser.parse(Tess4jNativeOcr.boundedTsv(text), 20, 20);
            assertThat(words.getFirst().getFirst().text()).isEqualTo("합성");
        }
    }

    @Test
    void 네이티브_출력도_헤더를_포함한_1MiB_상한을_지킨다() {
        try (var text = new Memory(OcrEngine.MAX_OUTPUT_BYTES + 1L)) {
            text.setMemory(0, OcrEngine.MAX_OUTPUT_BYTES, (byte) 'a');
            text.setByte(OcrEngine.MAX_OUTPUT_BYTES, (byte) 0);
            assertThatThrownBy(() -> Tess4jNativeOcr.boundedTsv(text)).isInstanceOf(IOException.class);
        }
    }
}
