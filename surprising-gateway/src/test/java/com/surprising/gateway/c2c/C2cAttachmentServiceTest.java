package com.surprising.gateway.c2c;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.surprising.gateway.c2c.repository.C2cAttachmentRepository;
import com.surprising.gateway.c2c.service.C2cAttachmentService;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

class C2cAttachmentServiceTest {
    @Test
    void rejectsOversizedAndTruncatedImagesBeforeAdmission() throws Exception {
        var attachments = mock(C2cAttachmentRepository.class);
        var service =
                new C2cAttachmentService(
                        attachments,
                        mock(),
                        mock(),
                        mock(),
                        mock(),
                        mock(),
                        mock(),
                        mock(),
                        mock(),
                        mock());
        var output = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(16001, 1, BufferedImage.TYPE_BYTE_BINARY), "png", output);
        byte[] png = output.toByteArray();
        var id = UUID.randomUUID();
        assertThatThrownBy(() ->
                        service.upload(
                                42, id, "PAYMENT_QR", null, null, "qr.png", "image/png", png))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("图片尺寸过大");
        assertThatThrownBy(() ->
                        service.upload(
                                42,
                                id,
                                "PAYMENT_QR",
                                null,
                                null,
                                "qr.png",
                                "image/png",
                                java.util.Arrays.copyOf(png, 8)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("图片无法读取");
        verifyNoInteractions(attachments);
    }
}
