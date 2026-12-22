package com.surprising.gateway.provider.support;

import com.surprising.trading.api.utils.Guards;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import javax.imageio.ImageIO;

public final class ImageDimensions {
    private ImageDimensions() {}

    public static void validate(byte[] bytes, String invalidImage, String tooLarge)
            throws IOException {
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            Guards.rejectIf(!readers.hasNext(), invalidImage);
            var reader = readers.next();
            try {
                reader.setInput(input);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                Guards.rejectIf(
                        width < 1
                                || height < 1
                                || width > 16000
                                || height > 16000
                                || (long) width * height > 40000000,
                        tooLarge);
            } finally {
                reader.dispose();
            }
        }
    }
}
