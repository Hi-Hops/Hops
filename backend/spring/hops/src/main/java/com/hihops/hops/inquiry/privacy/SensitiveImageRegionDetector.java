package com.hihops.hops.inquiry.privacy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.hihops.hops.image.domain.ImageRegion;
import com.hihops.hops.image.processing.ocr.OcrTsvParser.Word;

/** 현재 저장 정책인 민감 문구가 포함된 행 전체 가림을 유지한다. */
final class SensitiveImageRegionDetector {
    private static final Pattern EMAIL_RUN = Pattern.compile("[a-z0-9._%+@-]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern EMAIL_DOMAIN = Pattern.compile("[a-z0-9.-]+", Pattern.CASE_INSENSITIVE);
    private SensitiveImageRegionDetector() { }

    static List<ImageRegion> detect(List<List<Word>> lines, int width, int height) throws IOException {
        List<ImageRegion> regions = new ArrayList<>();
        long area = 0;
        for (var line : lines) {
            String spaced = line.stream().map(Word::text).collect(Collectors.joining(" "));
            if (spaced.length() > 4096) throw new IOException();
            String compact = spaced.replaceAll("\\s", "");
            if (!sensitive(spaced) && !sensitive(compact)) continue;
            int left = line.stream().mapToInt(Word::x).min().orElseThrow();
            int top = line.stream().mapToInt(Word::y).min().orElseThrow();
            int right = line.stream().mapToInt(word -> word.x() + word.width()).max().orElseThrow();
            int bottom = line.stream().mapToInt(word -> word.y() + word.height()).max().orElseThrow();
            area += (long) (right - left) * (bottom - top);
            if (area > 2L * width * height) throw new IOException();
            regions.add(new ImageRegion(left, top, right - left, bottom - top));
        }
        return List.copyOf(regions);
    }

    private static boolean sensitive(String text) {
        return !SensitiveTextMasker.mask(text).equals(text) || containsEmail(text);
    }

    private static boolean containsEmail(String text) {
        var runs = EMAIL_RUN.matcher(text);
        while (runs.find()) {
            String[] parts = runs.group().split("@", -1);
            for (int index = 0; index + 1 < parts.length; index++) {
                if (parts[index].isEmpty()) continue;
                var domain = EMAIL_DOMAIN.matcher(parts[index + 1]);
                if (!domain.lookingAt()) continue;
                String value = domain.group().replaceFirst("[.-]+$", "");
                int dot = value.lastIndexOf('.');
                if (dot > 0 && value.substring(dot + 1).matches("[A-Za-z]{2,}")) return true;
            }
        }
        return false;
    }

}
