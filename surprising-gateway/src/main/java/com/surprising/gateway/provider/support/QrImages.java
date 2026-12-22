package com.surprising.gateway.provider.support;

import com.google.zxing.common.BitMatrix;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import javax.imageio.ImageIO;

/** ZXing 负责编码，JDK 按矩阵原始尺寸绘制，不缩放或插值。 */
public final class QrImages {
    private QrImages() {}

    public static BufferedImage image(BitMatrix matrix, int foreground) {
        int width = matrix.getWidth();
        int height = matrix.getHeight();
        var image =
                new BufferedImage(
                        width,
                        height,
                        foreground == 0xFF000000
                                ? BufferedImage.TYPE_BYTE_BINARY
                                : BufferedImage.TYPE_INT_RGB);
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                row[x] = matrix.get(x, y) ? foreground : 0xFFFFFFFF;
            }
            image.setRGB(0, y, width, 1, row, 0, width);
        }
        return image;
    }

    public static byte[] png(BitMatrix matrix) throws IOException {
        var output = new ByteArrayOutputStream();
        if (!ImageIO.write(image(matrix, 0xFF000000), "PNG", output)) {
            throw new IOException("PNG writer unavailable");
        }
        return output.toByteArray();
    }
}
