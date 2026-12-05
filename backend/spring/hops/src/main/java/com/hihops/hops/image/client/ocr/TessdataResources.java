package com.hihops.hops.image.client.ocr;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;

/** 빌드에서 검증한 언어 데이터만 추출한다. 이미지·OCR 문구는 파일로 쓰지 않는다. */
@Component
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class TessdataResources implements AutoCloseable {
    private static final List<String> LANGUAGES = List.of("eng", "kor");
    private Path directory;

    public synchronized Path directory() throws Exception {
        if (directory != null) return directory;
        var hashes = new Properties();
        try (var input = new ClassPathResource("hops-ocr/tessdata/sha256.properties").getInputStream()) {
            hashes.load(input);
        }
        Path created = Files.createTempDirectory("hops-ocr-data-");
        created.toFile().deleteOnExit();
        try {
            for (String language : LANGUAGES) {
                byte[] data;
                try (var input = new ClassPathResource("hops-ocr/tessdata/" + language + ".traineddata").getInputStream()) {
                    data = input.readNBytes(8 * 1024 * 1024 + 1);
                }
                String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
                if (data.length == 0 || data.length > 8 * 1024 * 1024 || !digest.equals(hashes.getProperty(language))) {
                    throw new IOException("OCR 언어 데이터를 확인할 수 없습니다");
                }
                Path file = created.resolve(language + ".traineddata");
                file.toFile().deleteOnExit();
                Files.write(file, data);
            }
            directory = created;
            return created;
        } finally {
            if (directory == null) remove(created);
        }
    }

    @Override
    @PreDestroy
    public synchronized void close() {
        if (directory != null) {
            remove(directory);
            directory = null;
        }
    }

    private static void remove(Path created) {
        try {
            for (String language : LANGUAGES) Files.deleteIfExists(created.resolve(language + ".traineddata"));
            Files.deleteIfExists(created);
        } catch (IOException deferred) {
            // Windows의 열린 파일 등은 JVM 종료 시 재시도한다. 사용자가 지정한 경로는 삭제하지 않는다.
        }
    }
}
