package com.surprising.gateway.provider.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.zxing.common.BitMatrix;
import java.io.ByteArrayInputStream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

class QrImagesTest {
    @Test
    void preservesEveryPixelForPngAndPoster() throws Exception {
        var matrix = new BitMatrix(11, 7);
        matrix.set(0, 0);
        matrix.set(10, 6);
        matrix.set(8, 3);
        var png = ImageIO.read(new ByteArrayInputStream(QrImages.png(matrix)));
        var poster = QrImages.image(matrix, 0xFF0A0D1A);
        assertThat(png.getWidth()).isEqualTo(11);
        assertThat(png.getHeight()).isEqualTo(7);
        for (int y = 0; y < matrix.getHeight(); y++) {
            for (int x = 0; x < matrix.getWidth(); x++) {
                boolean dark = matrix.get(x, y);
                assertThat(png.getRGB(x, y)).isEqualTo(dark ? 0xFF000000 : 0xFFFFFFFF);
                assertThat(poster.getRGB(x, y)).isEqualTo(dark ? 0xFF0A0D1A : 0xFFFFFFFF);
            }
        }
    }
}
