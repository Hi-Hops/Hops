package com.hihops.hops.image.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.hihops.hops.image.config.ImageProcessingProperties;
import com.hihops.hops.image.domain.ImageProcessingException;
import com.hihops.hops.image.domain.ImagePurpose;
import com.hihops.hops.image.service.port.ImageProcessingPolicy;

class ImageProcessingServiceTest {
    private static final byte[] PNG = {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a};
    private final ImageProcessingProperties properties = new ImageProcessingProperties(2, Duration.ofSeconds(15));

    @Test
    void 요청한_용도만_실행하고_처리_버전과_바이트를_보존한다() {
        var inquiryCalls = new AtomicInteger();
        var profileCalls = new AtomicInteger();
        var service = new ImageProcessingService(List.of(policy(ImagePurpose.INQUIRY_ATTACHMENT, inquiryCalls),
                policy(ImagePurpose.PROFILE, profileCalls)), properties);
        var result = service.process(ImagePurpose.PROFILE, PNG);
        assertThat(result.purpose()).isEqualTo(ImagePurpose.PROFILE);
        assertThat(result.policyVersion()).isEqualTo("test-PROFILE");
        assertThat(profileCalls.get()).isEqualTo(1);
        assertThat(inquiryCalls.get()).isZero();
        byte[] content = result.content();
        content[0] = 0;
        assertThat(result.content()).isEqualTo(PNG);
    }

    @Test
    void 문의_정책이_없어도_프로필_정책으로_대체하지_않는다() {
        var profileCalls = new AtomicInteger();
        var service = new ImageProcessingService(List.of(policy(ImagePurpose.PROFILE, profileCalls)), properties);
        assertThatThrownBy(() -> service.process(ImagePurpose.INQUIRY_ATTACHMENT, PNG))
                .isInstanceOfSatisfying(ImageProcessingException.class,
                        error -> assertThat(error.reason()).isEqualTo(ImageProcessingException.Reason.POLICY_UNAVAILABLE));
        assertThat(profileCalls.get()).isZero();
    }

    @Test
    void 용도가_달라도_공통_처리_동시실행_상한을_지킨다() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var profileCalls = new AtomicInteger();
        var inquiry = new ImageProcessingPolicy() {
            public ImagePurpose purpose() { return ImagePurpose.INQUIRY_ATTACHMENT; }
            public String version() { return "test-inquiry"; }
            public byte[] process(byte[] input) {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException();
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException();
                }
                return PNG;
            }
        };
        var service = new ImageProcessingService(List.of(inquiry, policy(ImagePurpose.PROFILE, profileCalls)),
                new ImageProcessingProperties(1, Duration.ofSeconds(15)));
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = workers.submit(() -> service.process(ImagePurpose.INQUIRY_ATTACHMENT, PNG));
            try {
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> service.process(ImagePurpose.PROFILE, PNG))
                        .isInstanceOfSatisfying(ImageProcessingException.class,
                                error -> assertThat(error.reason()).isEqualTo(ImageProcessingException.Reason.BUSY));
                assertThat(profileCalls.get()).isZero();
            } finally { release.countDown(); }
            assertThat(pending.get(3, TimeUnit.SECONDS).purpose()).isEqualTo(ImagePurpose.INQUIRY_ATTACHMENT);
        }
        assertThat(service.process(ImagePurpose.PROFILE, PNG).content()).isEqualTo(PNG);
    }

    @Test
    void 같은_용도의_중복_정책은_시작시_거부한다() {
        var one = policy(ImagePurpose.PROFILE, new AtomicInteger());
        assertThatThrownBy(() -> new ImageProcessingService(List.of(one, one), properties)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 잘못된_정책_출력을_성공으로_반환하지_않고_실패후_슬롯을_반납한다() {
        var calls = new AtomicInteger();
        var policy = new ImageProcessingPolicy() {
            public ImagePurpose purpose() { return ImagePurpose.PROFILE; }
            public String version() { return "test-version"; }
            public byte[] process(byte[] input) { return calls.getAndIncrement() == 0 ? new byte[]{1, 2} : PNG; }
        };
        var service = new ImageProcessingService(List.of(policy), new ImageProcessingProperties(1, Duration.ofSeconds(15)));
        assertThatThrownBy(() -> service.process(ImagePurpose.PROFILE, PNG)).isInstanceOf(ImageProcessingException.class);
        assertThat(service.process(ImagePurpose.PROFILE, PNG).content()).isEqualTo(PNG);
    }

    private static ImageProcessingPolicy policy(ImagePurpose purpose, AtomicInteger calls) {
        return new ImageProcessingPolicy() {
            public ImagePurpose purpose() { return purpose; }
            public String version() { return "test-" + purpose; }
            public byte[] process(byte[] input) { calls.incrementAndGet(); return PNG; }
        };
    }
}
