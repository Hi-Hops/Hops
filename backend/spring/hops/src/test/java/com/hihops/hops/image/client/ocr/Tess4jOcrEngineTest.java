package com.hihops.hops.image.client.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.hihops.hops.image.config.ImageProcessingProperties;
import com.hihops.hops.image.domain.ImageProcessingException;
import com.hihops.hops.image.service.port.OcrEngine;

class Tess4jOcrEngineTest {
    @Test
    void 시간_초과_후_취소된_작업이_끝날_때까지_새_작업을_쌓지_않는다() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var ended = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var observedCancellation = new AtomicBoolean();
        try (var engine = new Tess4jOcrEngine(properties(100), (input, cancellation) -> {
            calls.incrementAndGet(); entered.countDown();
            try {
                // 네이티브 취소가 늦어지는 상황도 작업 수 제한을 유지해야 한다.
                while (release.getCount() != 0) {
                    try { release.await(); } catch (InterruptedException ignored) { }
                }
                observedCancellation.set(cancellation.isCancelled());
                return new byte[]{1};
            } finally { ended.countDown(); }
        })) {
            try {
                assertThatThrownBy(() -> engine.read(new byte[]{1})).isInstanceOf(TimeoutException.class);
                assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> engine.read(new byte[]{1}))
                        .isInstanceOfSatisfying(ImageProcessingException.class,
                                error -> assertThat(error.reason()).isEqualTo(ImageProcessingException.Reason.BUSY));
                assertThat(calls.get()).isEqualTo(1);
            } finally { release.countDown(); }
            assertThat(ended.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(observedCancellation.get()).isTrue();
        }
    }

    @Test
    void 대기_중_요청을_인터럽트하면_네이티브_작업도_취소한다() throws Exception {
        var entered = new CountDownLatch(1);
        var ended = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        try (var engine = new Tess4jOcrEngine(properties(3000), (input, cancellation) -> {
            entered.countDown();
            try { while (true) { cancellation.check(); Thread.sleep(10); } }
            finally { ended.countDown(); }
        })) {
            var caller = Thread.ofVirtual().start(() -> {
                try { engine.read(new byte[]{1}); } catch (Exception interrupted) { failure.set(interrupted); }
            });
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            caller.interrupt(); caller.join(2000);
            assertThat(caller.isAlive()).isFalse();
            assertThat(failure.get()).isInstanceOf(InterruptedException.class);
            assertThat(ended.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void 출력_초과와_연동_실패_후에도_용량을_회수하고_외부_오류를_노출하지_않는다() throws Exception {
        var calls = new AtomicInteger();
        try (var engine = new Tess4jOcrEngine(properties(3000), (input, cancellation) -> {
            return switch (calls.incrementAndGet()) {
                case 1 -> new byte[OcrEngine.MAX_OUTPUT_BYTES + 1];
                case 2 -> throw new UnsatisfiedLinkError("synthetic-sensitive-native-detail");
                default -> new byte[]{7};
            };
        })) {
            assertThatThrownBy(() -> engine.read(new byte[]{1})).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> engine.read(new byte[]{1})).isInstanceOf(IOException.class)
                    .hasMessageNotContaining("synthetic-sensitive-native-detail").hasNoCause();
            assertThat(engine.read(new byte[]{1})).containsExactly((byte) 7);
        }
    }

    @Test
    void 정상_결과와_원본_배열을_분리하고_잘못된_입력은_실행하지_않는다() throws Exception {
        var calls = new AtomicInteger();
        byte[] input = {1};
        try (var engine = new Tess4jOcrEngine(properties(3000), (bytes, cancellation) -> {
            calls.incrementAndGet(); bytes[0] = 9; return bytes;
        })) {
            assertThat(engine.read(input)).containsExactly((byte) 9);
            assertThat(input).containsExactly((byte) 1);
            assertThatThrownBy(() -> engine.read(new byte[0])).isInstanceOf(IOException.class);
            assertThat(calls.get()).isEqualTo(1);
        }
    }

    private ImageProcessingProperties properties(int millis) {
        return new ImageProcessingProperties(1, Duration.ofMillis(millis));
    }
}
