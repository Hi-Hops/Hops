package com.hihops.hops.image.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

/** 공통 모듈이 특정 업무의 구체 정책·테이블 서비스에 역으로 의존하지 않도록 검사한다. */
class ImageModuleBoundaryTest {
    @Test
    void 공통_이미지_소스는_문의나_프로필_업무_구현을_참조하지_않는다() throws Exception {
        var root = Path.of("src/main/java/com/hihops/hops/image");
        assertThat(root).isDirectory();
        try (var paths = Files.walk(root)) {
            var sources = paths.filter(path -> path.toString().endsWith(".java")).toList();
            assertThat(sources).isNotEmpty();
            for (var path : sources) {
                assertThat(Files.readString(path)).as(path.toString()).doesNotContain(
                        "com.hihops.hops.inquiry", "com.hihops.hops.user", "com.hihops.hops.ticket", "com.hihops.hops.agent",
                        "inquiry_image_attachment", "FROM message", "JOIN message");
            }
        }
    }
}
