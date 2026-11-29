package com.hihops.hops.image.client.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Color;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.hihops.hops.image.config.ImageProcessingProperties;
import com.hihops.hops.image.domain.ImagePurpose;
import com.hihops.hops.image.processing.ProfileImageProcessingPolicy;
import com.hihops.hops.image.service.ImageProcessingService;
import com.hihops.hops.inquiry.privacy.ImagePrivacyProtector;
import com.hihops.hops.inquiry.privacy.InquiryImageProcessingPolicy;

/** CLI 유무로 생략하지 않는다. 네이티브 실행 환경이 없으면 이 통합 검사는 실패한다. */
@Tag("ocr-integration")
class Tess4jOcrIntegrationTest {
    @BeforeAll
    static void verifyNativeRuntime() throws Exception {
        NativeRuntimeRequirements.verify();
    }
    @ParameterizedTest
    @ValueSource(strings = {"password: SyntheticSecret123", "비밀번호: SyntheticSecret123", "person@example.test"})
    void 실제_라이브러리로_민감_행을_가리고_일반_행과_프로필은_보존한다(String sensitive) throws Exception {
        var properties = new ImageProcessingProperties(2, Duration.ofSeconds(15));
        try (var data = new TessdataResources(); var engine = new Tess4jOcrEngine(properties, new Tess4jNativeOcr(data))) {
            var guard = new ImagePrivacyProtector(engine, properties);
            var service = new ImageProcessingService(List.of(new InquiryImageProcessingPolicy(guard),
                    new ProfileImageProcessingPolicy()), properties);
            var original = new BufferedImage(1000, 200, BufferedImage.TYPE_INT_RGB);
            var graphics = original.createGraphics();
            graphics.setColor(Color.WHITE); graphics.fillRect(0, 0, 1000, 200);
            graphics.setColor(Color.BLACK); graphics.setFont(new Font("Dialog", Font.PLAIN, 32));
            graphics.drawString("ERROR403 synthetic test screen", 20, 50);
            graphics.drawString(sensitive, 20, 130); graphics.dispose();
            var bytes = new ByteArrayOutputStream(); ImageIO.write(original, "png", bytes);
            var inquiry = service.process(ImagePurpose.INQUIRY_ATTACHMENT, bytes.toByteArray());
            var profile = service.process(ImagePurpose.PROFILE, bytes.toByteArray());
            var redacted = ImageIO.read(new ByteArrayInputStream(inquiry.content()));
            var normalized = ImageIO.read(new ByteArrayInputStream(profile.content()));
            int before = 0, after = 0;
            for (int x = 0; x < original.getWidth(); x++) for (int y = 0; y < original.getHeight(); y++) {
                assertThat(normalized.getRGB(x, y)).isEqualTo(original.getRGB(x, y));
                if (y < 70) assertThat(redacted.getRGB(x, y)).isEqualTo(original.getRGB(x, y));
                if (x >= 20 && x < 650 && y >= 100 && y < 130) {
                    if (original.getRGB(x, y) == Color.BLACK.getRGB()) before++;
                    if (redacted.getRGB(x, y) == Color.BLACK.getRGB()) after++;
                }
            }
            assertThat(after).as(sensitive).isGreaterThan(before * 2);
        }
    }

    @Test
    void 패키징한_두_언어_데이터만_추출하고_종료시_회수한다() throws Exception {
        var data = new TessdataResources();
        var directory = data.directory();
        try (data) {
            assertThat(Files.size(directory.resolve("eng.traineddata"))).isEqualTo(4_113_088);
            assertThat(Files.size(directory.resolve("kor.traineddata"))).isEqualTo(1_677_415);
        }
        assertThat(directory).doesNotExist();
    }

    @Test
    void 실제_OCR_작업을_취소한_뒤에도_다음_요청을_실행하고_자원을_회수한다() throws Exception {
        var properties = new ImageProcessingProperties(1, Duration.ofSeconds(15));
        var entered = new CountDownLatch(1);
        var ended = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        try (var data = new TessdataResources()) {
            var nativeOcr = new Tess4jNativeOcr(data);
            try (var engine = new Tess4jOcrEngine(properties, (input, cancellation) -> {
                entered.countDown();
                try { return nativeOcr.read(input, cancellation); }
                finally { ended.countDown(); }
            })) {
                var large = new BufferedImage(1800, 1800, BufferedImage.TYPE_INT_RGB);
                var graphics = large.createGraphics();
                graphics.setColor(Color.WHITE); graphics.fillRect(0, 0, 1800, 1800);
                graphics.setColor(Color.BLACK); graphics.setFont(new Font("Dialog", Font.PLAIN, 18));
                for (int y = 30; y < 1780; y += 24) graphics.drawString("ERROR403 synthetic test screen ".repeat(3), 20, y);
                graphics.dispose();
                var bytes = new ByteArrayOutputStream(); ImageIO.write(large, "png", bytes);
                var caller = Thread.ofVirtual().start(() -> {
                    try { engine.read(bytes.toByteArray()); } catch (Exception cancelled) { failure.set(cancelled); }
                });
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                Thread.sleep(20);
                caller.interrupt(); caller.join(2000);
                assertThat(caller.isAlive()).isFalse();
                assertThat(failure.get()).isInstanceOf(InterruptedException.class);
                assertThat(ended.await(5, TimeUnit.SECONDS)).isTrue();
                var small = new ByteArrayOutputStream();
                ImageIO.write(new BufferedImage(40, 40, BufferedImage.TYPE_INT_RGB), "png", small);
                assertThat(engine.read(small.toByteArray())).isNotEmpty();
            }
        }
    }
}
