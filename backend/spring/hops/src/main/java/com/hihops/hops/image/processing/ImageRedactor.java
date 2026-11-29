package com.hihops.hops.image.processing;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.util.List;

import com.hihops.hops.image.domain.ImageRegion;

/** 불투명 배경과 가림 영역을 픽셀에 적용한다. */
public final class ImageRedactor {
    private ImageRedactor() { }

    public static BufferedImage opaque(BufferedImage source) {
        var image = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, image.getWidth(), image.getHeight());
            graphics.drawImage(source, 0, 0, null);
        } finally { graphics.dispose(); }
        return image;
    }

    public static void redact(BufferedImage image, List<ImageRegion> regions) {
        var graphics = image.createGraphics();
        try {
            graphics.setColor(Color.BLACK);
            for (var region : regions) graphics.fillRect(region.x(), region.y(), region.width(), region.height());
        } finally { graphics.dispose(); }
    }
}
