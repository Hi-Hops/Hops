package com.hihops.hops.image.client.ocr;

import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.hihops.hops.image.config.ImageProcessingProperties;
import com.hihops.hops.image.domain.ImageLimits;
import com.hihops.hops.image.domain.ImageProcessingException;
import com.hihops.hops.image.service.port.OcrEngine;

import jakarta.annotation.PreDestroy;

/** 요청 기한과 작업 수를 제한한다. 취소된 네이티브 작업의 자원은 해당 작업이 끝날 때 회수한다. */
@Component
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class Tess4jOcrEngine implements OcrEngine, AutoCloseable {
    private final NativeRecognition recognition;
    private final long timeoutNanos;
    private final Semaphore slots;
    private final ThreadPoolExecutor workers;

    @Autowired
    public Tess4jOcrEngine(ImageProcessingProperties properties, Tess4jNativeOcr nativeOcr) {
        this(properties, nativeOcr::read);
    }

    Tess4jOcrEngine(ImageProcessingProperties properties, NativeRecognition recognition) {
        this.recognition = recognition;
        this.timeoutNanos = properties.ocrTimeout().toNanos();
        int concurrency = properties.processingConcurrency();
        this.slots = new Semaphore(concurrency);
        var sequence = new AtomicLong();
        this.workers = new ThreadPoolExecutor(concurrency, concurrency, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(concurrency), task -> {
                    var thread = new Thread(task, "hops-ocr-" + sequence.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public byte[] read(byte[] image) throws Exception {
        if (image == null || image.length == 0 || image.length > ImageLimits.MAX_OUTPUT_BYTES) throw new IOException();
        if (!slots.tryAcquire()) throw new ImageProcessingException(ImageProcessingException.Reason.BUSY);
        var cancellation = new Cancellation(System.nanoTime() + timeoutNanos);
        var result = new CompletableFuture<byte[]>();
        try {
            workers.execute(() -> recognize(image, cancellation, result));
        } catch (RejectedExecutionException unavailable) {
            slots.release();
            throw new ImageProcessingException(ImageProcessingException.Reason.BUSY);
        }
        try {
            return result.get(Math.max(1, cancellation.remainingNanos()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException | TimeoutException cancelled) {
            cancellation.cancel();
            result.cancel(false);
            throw cancelled;
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof InterruptedException interrupted) throw interrupted;
            if (failure.getCause() instanceof TimeoutException timeout) throw timeout;
            throw new IOException("OCR을 완료할 수 없습니다");
        }
    }

    private void recognize(byte[] image, Cancellation cancellation, CompletableFuture<byte[]> result) {
        byte[] output = null;
        Throwable failure = null;
        cancellation.attach();
        try {
            cancellation.check();
            output = recognition.read(image.clone(), cancellation);
            if (output == null || output.length > MAX_OUTPUT_BYTES) throw new IOException();
            cancellation.check();
        } catch (Throwable unavailable) {
            failure = unavailable;
        } finally {
            cancellation.detach();
            slots.release();
        }
        if (failure == null) result.complete(output);
        else result.completeExceptionally(failure);
    }

    @Override
    @PreDestroy
    public void close() {
        workers.shutdownNow();
        try {
            workers.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @FunctionalInterface
    interface NativeRecognition {
        byte[] read(byte[] image, Cancellation cancellation) throws Exception;
    }

    static final class Cancellation {
        private final long deadline;
        private volatile boolean cancelled;
        private Thread worker;

        Cancellation(long deadline) { this.deadline = deadline; }
        long remainingNanos() { return deadline - System.nanoTime(); }
        boolean isCancelled() { return cancelled || remainingNanos() <= 0 || Thread.currentThread().isInterrupted(); }

        synchronized void attach() {
            worker = Thread.currentThread();
            if (cancelled) worker.interrupt();
        }

        synchronized void detach() { worker = null; }

        synchronized void cancel() {
            cancelled = true;
            if (worker != null) worker.interrupt();
        }

        void check() throws InterruptedException, TimeoutException {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (cancelled || remainingNanos() <= 0) throw new TimeoutException();
        }
    }
}
