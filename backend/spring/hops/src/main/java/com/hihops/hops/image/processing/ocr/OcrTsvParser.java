package com.hihops.hops.image.processing.ocr;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

import com.hihops.hops.image.service.port.OcrEngine;

/** Tesseract TSV를 크기와 좌표가 검증된 행·단어로 바꾼다. */
public final class OcrTsvParser {
    private OcrTsvParser() { }

    public static List<List<Word>> parse(byte[] tsv, int imageWidth, int imageHeight) throws IOException {
        if (tsv.length > OcrEngine.MAX_OUTPUT_BYTES) throw new IOException();
        var lines = new LinkedHashMap<String, List<Word>>();
        int words = 0;
        boolean header = false;
        for (String row : new String(tsv, StandardCharsets.UTF_8).split("\n")) {
            if (row.startsWith("level\t")) { header = true; continue; }
            if (row.isBlank()) continue;
            String[] cells = row.replaceFirst("\r$", "").split("\t", -1);
            if (cells.length != 12) throw new IOException();
            if (!"5".equals(cells[0]) || cells[11].isBlank()) continue;
            if (++words > 10_000 || cells[11].length() > 256) throw new IOException();
            int x = Integer.parseInt(cells[6]), y = Integer.parseInt(cells[7]);
            int width = Integer.parseInt(cells[8]), height = Integer.parseInt(cells[9]);
            if (x < 0 || y < 0 || width < 1 || height < 1
                    || (long) x + width > imageWidth || (long) y + height > imageHeight) throw new IOException();
            String line = String.join(":", cells[1], cells[2], cells[3], cells[4]);
            lines.computeIfAbsent(line, unused -> new ArrayList<>()).add(new Word(x, y, width, height, cells[11]));
        }
        if (!header) throw new IOException();
        return lines.values().stream().map(List::copyOf).toList();
    }

    public record Word(int x, int y, int width, int height, String text) { }
}
