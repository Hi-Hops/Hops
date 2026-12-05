package com.hihops.hops.image.processing;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.util.List;

import com.hihops.hops.image.domain.ImageRegion;

/** 탐지한 영역을 불투명한 검은 픽셀로 덮는다. */
public final class ImageRedactor {
    private ImageRedactor() { }

    public static void redact(BufferedImage image, List<ImageRegion> regions) {
        var graphics = image.createGraphics();
        try {
            graphics.setColor(Color.BLACK);
            for (var region : regions) graphics.fillRect(region.x(), region.y(), region.width(), region.height());
        } finally { graphics.dispose(); }
    }
}
