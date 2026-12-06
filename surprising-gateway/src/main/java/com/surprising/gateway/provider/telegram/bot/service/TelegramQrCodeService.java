package com.surprising.gateway.provider.telegram.bot.service;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.client.j2se.MatrixToImageConfig;
import com.google.zxing.client.j2se.MatrixToImageWriter;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import com.surprising.trading.api.utils.Guards;
import java.io.ByteArrayOutputStream;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class TelegramQrCodeService {
    public byte[] generateQrCodePng(String text, int width, int height) {
        Guards.requireNonBlank(text, "text for QR code cannot be empty");
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            MatrixToImageWriter.writeToStream(encodeMatrix(text, width, height, 1), "PNG", out);
            return out.toByteArray();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to generate QR code", e);
        }
    }

    /** 生成与 Web 返佣页同款逻辑的 900x1360 机构级专属邀请函海报 PNG。 */
    public byte[] generateInvitationPosterPng(
            String inviteCode, String inviteLink, double rebateRatePercent, long userId) {
        Guards.requireNonBlank(inviteCode, "inviteCode cannot be empty");
        Guards.rejectIf(Guards.isBlank(inviteLink), "inviteLink cannot be empty");
        try {
            BitMatrix matrix =
                    encodeMatrix(
                            inviteLink,
                            TelegramAffiliatePosterRenderer.QR_SIZE,
                            TelegramAffiliatePosterRenderer.QR_SIZE,
                            2);
            var qrImage =
                    MatrixToImageWriter.toBufferedImage(
                            matrix, new MatrixToImageConfig(0xFF0A0D1A, 0xFFFFFFFF));
            return TelegramAffiliatePosterRenderer.renderPng(
                    inviteCode.trim(), inviteLink.trim(), rebateRatePercent, userId, qrImage);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to generate invitation poster", e);
        }
    }

    private static BitMatrix encodeMatrix(String text, int width, int height, int margin)
            throws Exception {
        return new QRCodeWriter()
                .encode(
                        text,
                        BarcodeFormat.QR_CODE,
                        width,
                        height,
                        Map.of(
                                EncodeHintType.CHARACTER_SET,
                                "UTF-8",
                                EncodeHintType.MARGIN,
                                margin,
                                EncodeHintType.ERROR_CORRECTION,
                                ErrorCorrectionLevel.M));
    }
}
