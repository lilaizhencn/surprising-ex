package com.surprising.gateway.provider.support;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

class ImageDimensionsTest {
    @Test
    void checksBothAxesAndPreservesCallerMessages() throws Exception {
        ImageDimensions.validate(png(16000, 1), "invalid", "too large");
        for (byte[] bytes : new byte[][] {png(16001, 1), png(1, 16001)}) {
            assertThatThrownBy(() -> ImageDimensions.validate(bytes, "invalid", "too large"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("too large");
        }
        assertThatThrownBy(() -> ImageDimensions.validate(new byte[0], "图片格式无效", "图片尺寸过大"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("图片格式无效");
    }

    private byte[] png(int width, int height) throws Exception {
        var output = new ByteArrayOutputStream();
        ImageIO.write(
                new BufferedImage(width, height, BufferedImage.TYPE_BYTE_BINARY), "png", output);
        return output.toByteArray();
    }
}
