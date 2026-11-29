package com.hihops.hops.image.client.storage;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.hihops.hops.image.domain.ImageStorageException;

/** 본문 크기를 수신 중 제한하고 헤더 이후의 느린 본문도 전체 수신 deadline으로 취소한다. */
final class PresignedHttpTransport implements AutoCloseable {
    private final HttpClient client;

    PresignedHttpTransport(Duration connectTimeout) {
        client = HttpClient.newBuilder().connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    HttpResponse<byte[]> send(HttpRequest request, int maxBytes) {
        CompletableFuture<HttpResponse<byte[]>> pending = null;
        try {
            pending = client.sendAsync(request, info -> new LimitedBody(maxBytes));
            return pending.get(request.timeout().orElseThrow().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ImageStorageException();
        } catch (ExecutionException | TimeoutException | IllegalArgumentException | CancellationException exception) {
            throw new ImageStorageException();
        } finally {
            if (pending != null && !pending.isDone()) pending.cancel(true);
        }
    }

    @Override
    public void close() {
        client.close();
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private final int maxBytes;
        private Flow.Subscription subscription;
        private long received;
        private boolean done;

        LimitedBody(int maxBytes) { this.maxBytes = maxBytes; }

        @Override
        public CompletionStage<byte[]> getBody() { return delegate.getBody(); }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            delegate.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (done) return;
            for (var buffer : buffers) received += buffer.remaining();
            if (received > maxBytes) {
                done = true;
                subscription.cancel();
                delegate.onError(new IOException("이미지 저장소 응답 크기 초과"));
            } else {
                delegate.onNext(buffers);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            if (!done) { done = true; delegate.onError(throwable); }
        }

        @Override
        public void onComplete() {
            if (!done) { done = true; delegate.onComplete(); }
        }
    }
}
