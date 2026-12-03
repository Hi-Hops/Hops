package com.hihops.hops.image.processing;

import static com.hihops.hops.image.domain.ImageLimits.MAX_DIMENSION;
import static com.hihops.hops.image.domain.ImageLimits.MAX_INPUT_BYTES;
import static com.hihops.hops.image.domain.ImageLimits.MAX_OUTPUT_BYTES;
import static com.hihops.hops.image.domain.ImageLimits.MAX_PIXELS;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.Locale;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/** 전송된 PNG·JPEG를 검증하고 이미지 메타데이터 없이 PNG로 다시 인코딩한다. */
public final class ImageNormalizer {

    private ImageNormalizer() {
    }

    /** 형식·메타데이터 정규화만 수행한다. 개인정보 가림 여부는 용도별 정책이 결정한다. */
    public static byte[] sanitize(byte[] input) throws IOException {
        return encode(decode(input));
    }

    public static BufferedImage decode(byte[] input) throws IOException {
        return decode(input, MAX_INPUT_BYTES, false);
    }

    /** 문의 OCR은 정규화 단계에서 불투명 RGB를 만들어 전체 크기 복사본을 추가하지 않는다. */
    public static BufferedImage decodeOpaque(byte[] input) throws IOException {
        return decode(input, MAX_INPUT_BYTES, true);
    }

    /** 검증·재인코딩한 서버 출력은 원 입력보다 커질 수 있다. 기하 크기 제한은 동일하다. */
    public static BufferedImage decodeProcessed(byte[] input) throws IOException {
        return decode(input, MAX_OUTPUT_BYTES, false);
    }

    private static BufferedImage decode(byte[] input, int maximumBytes, boolean opaque) throws IOException {
        if (input.length == 0 || input.length > maximumBytes) {
            throw new IllegalArgumentException("이미지 파일 크기가 허용 범위를 벗어났습니다");
        }
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(input))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) {
                throw new IllegalArgumentException("지원하지 않는 이미지입니다");
            }
            ImageReader reader = readers.next();
            try {
                String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                if (!format.equals("png") && !format.equals("jpeg")) {
                    throw new IllegalArgumentException("지원하지 않는 이미지입니다");
                }
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || width > MAX_DIMENSION || height > MAX_DIMENSION
                        || (long) width * height > MAX_PIXELS) {
                    throw new IllegalArgumentException("이미지 크기가 허용 범위를 벗어났습니다");
                }
                BufferedImage image = reader.read(0);
                if (image == null) {
                    throw new IllegalArgumentException("이미지를 읽을 수 없습니다");
                }
                BufferedImage clean = new BufferedImage(width, height,
                        !opaque && image.getColorModel().hasAlpha() ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
                if (opaque) {
                    var graphics = clean.createGraphics();
                    try {
                        graphics.setColor(Color.WHITE);
                        graphics.fillRect(0, 0, width, height);
                        graphics.drawImage(image, 0, 0, null);
                    } finally { graphics.dispose(); image.flush(); }
                    return clean;
                }
                int[] row = new int[width];
                for (int y = 0; y < height; y++) {
                    image.getRGB(0, y, width, 1, row, 0, width);
                    if (image.getColorModel().hasAlpha()) {
                        for (int x = 0; x < width; x++) {
                            if ((row[x] >>> 24) == 0) row[x] = 0;
                        }
                    }
                    clean.setRGB(0, y, width, 1, row, 0, width);
                }
                return clean;
            } finally {
                reader.dispose();
            }
        }
    }
    public static byte[] encode(BufferedImage image) throws IOException {
        var output = new ByteArrayOutputStream();
        try (var stream = new MemoryCacheImageOutputStream(output)) {
            if (!ImageIO.write(image, "png", stream)) throw new IOException();
        }
        if (output.size() > MAX_OUTPUT_BYTES) throw new IOException();
        return output.toByteArray();
    }

}
