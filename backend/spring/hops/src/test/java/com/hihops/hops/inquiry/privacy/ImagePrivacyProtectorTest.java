package com.hihops.hops.inquiry.privacy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.hihops.hops.image.config.ImageProcessingProperties;
import com.hihops.hops.image.domain.ImageProcessingException;

class ImagePrivacyProtectorTest {
    private static final String HEADER = "level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext\n";

    @Test
    void OCR이_진행중이면_한도를_초과한_호출을_막고_완료후_슬롯을_반납한다() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var properties = new ImageProcessingProperties(1, Duration.ofSeconds(15));
        var protector = new ImagePrivacyProtector(input -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IOException();
            return HEADER.getBytes(StandardCharsets.UTF_8);
        }, properties);
        byte[] input = image();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = workers.submit(() -> protector.protect(input));
            try {
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> protector.protect(input)).isInstanceOfSatisfying(ImageProcessingException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(ImageProcessingException.Reason.BUSY));
            } finally { release.countDown(); }
            assertThat(pending.get(3, TimeUnit.SECONDS)).isNotEmpty();
            assertThat(protector.protect(input)).isNotEmpty();
        }
    }

    @Test
    void OCR_장애_후에도_다음_요청을_처리하고_원문_예외를_보존하지_않는다() throws Exception {
        var calls = new AtomicInteger();
        var protector = new ImagePrivacyProtector(input -> {
            if (calls.getAndIncrement() == 0) throw new IOException("synthetic-secret");
            return HEADER.getBytes(StandardCharsets.UTF_8);
        });
        byte[] input = image();
        assertThatThrownBy(() -> protector.protect(input)).isInstanceOfSatisfying(ImageProcessingException.class, failure -> {
            assertThat(failure.reason()).isEqualTo(ImageProcessingException.Reason.OCR_FAILED);
            assertThat(failure.getCause()).isNull();
            assertThat(failure.getMessage()).doesNotContain("synthetic-secret");
        });
        assertThat(protector.protect(input)).isNotEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ".", "...", "-", ",-", "/"})
    void 이메일_뒤_구두점이_있어도_가린다(String suffix) throws Exception {
        var guard = new ImagePrivacyProtector(image -> (HEADER
                + "5\t1\t1\t1\t1\t1\t10\t10\t100\t20\t90\tperson@example.test" + suffix + "\n").getBytes(StandardCharsets.UTF_8));
        var guarded = ImageIO.read(new ByteArrayInputStream(guard.protect(image())));
        assertThat(guarded.getRGB(20, 20)).isEqualTo(Color.BLACK.getRGB());
    }

    @Test
    void 탐지된_행을_불투명하게_가리고_다른_행은_보존한다() throws Exception {
        var guard = new ImagePrivacyProtector(image -> (HEADER
                + "5\t1\t1\t1\t1\t1\t10\t10\t100\t20\t90\tperson@example.test\n"
                + "5\t1\t1\t1\t2\t1\t10\t50\t100\t20\t90\tERROR403\n").getBytes(StandardCharsets.UTF_8));
        var result = ImageIO.read(new ByteArrayInputStream(guard.protect(image())));
        assertThat(result.getRGB(20, 20)).isEqualTo(Color.BLACK.getRGB());
        assertThat(result.getRGB(20, 60)).isEqualTo(Color.WHITE.getRGB());
        assertThat(result.getColorModel().hasAlpha()).isFalse();
    }

    @Test
    void OCR_실패와_범위를_벗어난_좌표를_원본으로_대체하지_않는다() throws Exception {
        byte[] input = image();
        var failed = new ImagePrivacyProtector(data -> { throw new IOException("가짜 민감 오류"); });
        assertThatThrownBy(() -> failed.protect(input)).isInstanceOf(ImageProcessingException.class)
                .hasMessageNotContaining("가짜 민감 오류");
        var invalid = new ImagePrivacyProtector(data -> (HEADER
                + "5\t1\t1\t1\t1\t1\t-1\t0\t100\t20\t90\tperson@example.test\n").getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> invalid.protect(input)).isInstanceOf(ImageProcessingException.class);
    }

    @Test
    void 빈_영역_TSV_행을_허용하고_누락된_헤더와_초과_출력을_거부한다() throws Exception {
        byte[] input = image();
        var blank = new ImagePrivacyProtector(data -> (HEADER
                + "1\t1\t0\t0\t0\t0\t0\t0\t200\t100\t-1\t\n").getBytes(StandardCharsets.UTF_8));
        assertThat(blank.protect(input)).isNotEmpty();
        assertThatThrownBy(() -> new ImagePrivacyProtector(data -> new byte[0]).protect(input))
                .isInstanceOf(ImageProcessingException.class);
        assertThatThrownBy(() -> new ImagePrivacyProtector(data -> new byte[1024 * 1024 + 1]).protect(input))
                .isInstanceOf(ImageProcessingException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"word", "line", "count", "area"})
    void OCR_단어_행_개수와_겹침_면적_한도를_검사한다(String kind) throws Exception {
        var tsv = new StringBuilder(HEADER);
        int count = switch (kind) { case "count" -> 10_001; case "line" -> 17; case "area" -> 3; default -> 1; };
        for (int index = 0; index < count; index++) {
            int line = kind.equals("line") ? 1 : index + 1;
            String text = switch (kind) { case "word" -> "a".repeat(257); case "line" -> "a".repeat(256); case "area" -> "password:synthetic"; default -> "word"; };
            tsv.append("5\t1\t1\t1\t").append(line).append("\t1\t0\t0\t200\t100\t90\t").append(text).append('\n');
        }
        var guard = new ImagePrivacyProtector(data -> tsv.toString().getBytes(StandardCharsets.UTF_8));
        byte[] input = image();
        assertThatThrownBy(() -> guard.protect(input)).isInstanceOf(ImageProcessingException.class);
    }

    private static byte[] image() throws Exception {
        var image = new BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics(); graphics.setColor(Color.WHITE); graphics.fillRect(0, 0, 200, 100); graphics.dispose();
        var bytes = new ByteArrayOutputStream(); ImageIO.write(image, "png", bytes); return bytes.toByteArray();
    }
}
