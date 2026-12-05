package com.hihops.hops.image.client.ocr;

import java.io.IOException;
import java.lang.ref.Reference;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.hihops.hops.image.processing.ImageNormalizer;
import com.hihops.hops.image.service.port.OcrEngine;

import com.sun.jna.Pointer;
import net.sourceforge.tess4j.ITessAPI;
import net.sourceforge.tess4j.TessAPI;

import lombok.RequiredArgsConstructor;

/** Tess4J 네이티브 핸들·기한·취소·TSV 수집을 관리한다. 요청마다 독립된 핸들을 사용한다. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class Tess4jNativeOcr {
    private static final byte[] HEADER = "level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext\n"
            .getBytes(StandardCharsets.UTF_8);
    private final TessdataResources data;

    byte[] read(byte[] input, Tess4jOcrEngine.Cancellation cancellation) throws Exception {
        cancellation.check();
        NativeRuntimeRequirements.verify();
        var image = ImageNormalizer.decodeProcessed(input);
        ByteBuffer pixels = ByteBuffer.allocateDirect(Math.multiplyExact(Math.multiplyExact(image.getWidth(), image.getHeight()), 3));
        int[] row = new int[image.getWidth()];
        for (int y = 0; y < image.getHeight(); y++) {
            cancellation.check();
            image.getRGB(0, y, image.getWidth(), 1, row, 0, image.getWidth());
            for (int rgb : row) pixels.put((byte) (rgb >> 16)).put((byte) (rgb >> 8)).put((byte) rgb);
        }
        pixels.flip();
        String path = data.directory().toString();
        cancellation.check();
        TessAPI api = TessAPI.INSTANCE;
        var handle = api.TessBaseAPICreate();
        ITessAPI.ETEXT_DESC monitor = null;
        ITessAPI.TessCancelFunc cancel = (context, words) -> cancellation.isCancelled();
        Pointer text = null;
        try {
            if (handle == null || handle.getPointer() == null || api.TessBaseAPIInit3(handle, path, "eng+kor") != 0) {
                throw new IOException();
            }
            cancellation.check();
            api.TessBaseAPISetPageSegMode(handle, ITessAPI.TessPageSegMode.PSM_SPARSE_TEXT);
            if (api.TessBaseAPISetVariable(handle, "debug_file", System.getProperty("os.name").startsWith("Windows") ? "NUL" : "/dev/null") == 0) {
                throw new IOException();
            }
            api.TessBaseAPISetImage(handle, pixels, image.getWidth(), image.getHeight(), 3, image.getWidth() * 3);
            monitor = api.TessMonitorCreate();
            if (monitor == null || monitor.getPointer() == null) throw new IOException();
            // C API가 갱신한 네이티브 모니터를 JNA의 오래된 Java 필드로 덮어쓰지 않는다.
            monitor.setAutoSynch(false);
            api.TessMonitorSetCancelFunc(monitor, cancel);
            int remainingMillis = Math.toIntExact(Math.max(1, TimeUnit.NANOSECONDS.toMillis(cancellation.remainingNanos())));
            api.TessMonitorSetDeadlineMSecs(monitor, remainingMillis);
            int status = api.TessBaseAPIRecognize(handle, monitor);
            cancellation.check();
            if (status != 0) throw new IOException();
            text = api.TessBaseAPIGetTsvText(handle, 0);
            if (text == null) throw new IOException();
            return boundedTsv(text);
        } finally {
            try {
                if (text != null) api.TessDeleteText(text);
            } finally {
                try {
                    if (handle != null && handle.getPointer() != null) api.TessBaseAPIDelete(handle);
                } finally {
                    if (monitor != null && monitor.getPointer() != null) api.TessMonitorDelete(monitor);
                    Reference.reachabilityFence(cancel);
                    Reference.reachabilityFence(pixels);
                }
            }
        }
    }

    static byte[] boundedTsv(Pointer text) throws IOException {
        long length = text.indexOf(0, (byte) 0);
        if (length < 0 || length > OcrEngine.MAX_OUTPUT_BYTES - HEADER.length) throw new IOException();
        byte[] output = new byte[HEADER.length + (int) length];
        System.arraycopy(HEADER, 0, output, 0, HEADER.length);
        text.read(0, output, HEADER.length, (int) length);
        return output;
    }
}
