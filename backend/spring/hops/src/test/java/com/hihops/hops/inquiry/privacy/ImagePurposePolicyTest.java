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
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

import com.hihops.hops.image.config.ImageProcessingProperties;
import com.hihops.hops.image.domain.ImageProcessingException;
import com.hihops.hops.image.domain.ImagePurpose;
import com.hihops.hops.image.processing.ProfileImageProcessingPolicy;
import com.hihops.hops.image.service.ImageProcessingService;

class ImagePurposePolicyTest {
    private static final String TSV = "level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext\n"
            + "5\t1\t1\t1\t1\t1\t0\t0\t10\t10\t90\tperson@example.test\n";

    @Test
    void 동일_이미지도_문의는_OCR로_가리고_프로필은_정규화만_수행한다() throws Exception {
        var calls = new AtomicInteger();
        var properties = new ImageProcessingProperties(2, Duration.ofSeconds(15));
        var guard = new ImagePrivacyProtector(input -> {
            calls.incrementAndGet();
            return TSV.getBytes(StandardCharsets.UTF_8);
        }, properties);
        var service = new ImageProcessingService(List.of(new InquiryImageProcessingPolicy(guard),
                new ProfileImageProcessingPolicy()), properties);
        byte[] image = image();
        var inquiry = service.process(ImagePurpose.INQUIRY_ATTACHMENT, image);
        var profile = service.process(ImagePurpose.PROFILE, image);
        assertThat(ImageIO.read(new ByteArrayInputStream(inquiry.content())).getRGB(2, 2)).isEqualTo(Color.BLACK.getRGB());
        assertThat(ImageIO.read(new ByteArrayInputStream(profile.content())).getRGB(2, 2)).isEqualTo(Color.WHITE.getRGB());
        assertThat(inquiry.policyVersion()).isEqualTo(ImagePrivacyProtector.VERSION);
        assertThat(profile.policyVersion()).isEqualTo(ProfileImageProcessingPolicy.VERSION);
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void OCR_장애가_발생한_문의는_프로필_정책으로_우회하지_않는다() throws Exception {
        var properties = new ImageProcessingProperties(2, Duration.ofSeconds(15));
        var guard = new ImagePrivacyProtector(input -> { throw new IOException("synthetic failure"); }, properties);
        var service = new ImageProcessingService(List.of(new InquiryImageProcessingPolicy(guard),
                new ProfileImageProcessingPolicy()), properties);
        byte[] image = image();
        assertThatThrownBy(() -> service.process(ImagePurpose.INQUIRY_ATTACHMENT, image)).isInstanceOf(ImageProcessingException.class);
        assertThat(service.process(ImagePurpose.PROFILE, image).content()).isNotEmpty();
    }

    private static byte[] image() throws Exception {
        var image = new BufferedImage(20, 20, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(Color.WHITE);
        graphics.fillRect(0, 0, 20, 20);
        graphics.dispose();
        var output = new ByteArrayOutputStream();
        ImageIO.write(image, "png", output);
        return output.toByteArray();
    }
}
