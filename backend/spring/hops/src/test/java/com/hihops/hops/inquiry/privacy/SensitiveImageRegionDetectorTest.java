package com.hihops.hops.inquiry.privacy;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.hihops.hops.image.processing.ocr.OcrTsvParser.Word;

import tools.jackson.databind.json.JsonMapper;

class SensitiveImageRegionDetectorTest {
    static Stream<Arguments> sharedCases() throws Exception {
        var cases = JsonMapper.builder().build().readTree(
                Path.of("../../../contracts/fixtures/ocr-sensitive-tokens.json").toFile());
        var arguments = new ArrayList<Arguments>();
        for (var item : cases) {
            var words = new ArrayList<Word>();
            for (int index = 0; index < item.path("tokens").size(); index++) {
                words.add(new Word(10 + index * 80, 10, 70, 20, item.path("tokens").get(index).asString()));
            }
            arguments.add(Arguments.of(item.path("id").asString(), words, !item.path("sensitive").isEmpty()));
        }
        return arguments.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("sharedCases")
    void 공유_OCR_사례의_민감_행만_가린다(String name, List<Word> words, boolean sensitive) throws Exception {
        var regions = SensitiveImageRegionDetector.detect(List.of(words), 400, 50);
        assertThat(regions).hasSize(sensitive ? 1 : 0);
    }
}
