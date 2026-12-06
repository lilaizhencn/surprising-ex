package com.surprising.gateway.provider.telegram.bot.service;

import java.awt.*;
import java.awt.geom.Point2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import javax.imageio.ImageIO;

/** 与 Web 端 {@code posterGenerator.ts} 保持 1:1 视觉与数据结构一致的 900x1360 专属邀请函海报渲染器。 */
final class TelegramAffiliatePosterRenderer {
    static final int WIDTH = 900, HEIGHT = 1360, QR_SIZE = 248;
    private static final Color GOLD = new Color(0xf5, 0xc4, 0x51);
    private static final Color GOLD_LIGHT = new Color(0xf9, 0xdf, 0xa0);
    private static final Color SLATE_50 = new Color(0xf8, 0xfa, 0xfc);
    private static final Color SLATE_300 = new Color(0xcb, 0xd5, 0xe1);
    private static final Color SLATE_400 = new Color(0x94, 0xa3, 0xb8);
    private static final String SANS =
            pickFont(
                    "PingFang SC",
                    "Noto Sans CJK SC",
                    "Noto Sans SC",
                    "Source Han Sans SC",
                    "Microsoft YaHei",
                    "WenQuanYi Micro Hei",
                    "Helvetica Neue",
                    "Inter",
                    Font.SANS_SERIF);
    private static final String MONO =
            pickFont("JetBrains Mono", "SF Mono", "Menlo", "DejaVu Sans Mono", Font.MONOSPACED);

    private TelegramAffiliatePosterRenderer() {}

    static byte[] renderPng(
            String inviteCode,
            String inviteLink,
            double rebateRatePercent,
            long userId,
            BufferedImage qrImage)
            throws IOException {
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(
                    RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            drawBackground(g);
            drawHeaderAndHeadline(g);
            drawPillars(g, formatPercent(rebateRatePercent));
            drawInviteCodeCard(g, inviteCode, userId);
            drawBottomQrCard(g, inviteLink, qrImage);
            text(
                    g,
                    "AETERN · High-Performance Exchange & Derivatives",
                    76,
                    1306,
                    SANS,
                    Font.PLAIN,
                    15,
                    new Color(0x64, 0x74, 0x8b));
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "PNG", out);
        return out.toByteArray();
    }

    private static void drawBackground(Graphics2D g) {
        g.setPaint(
                new LinearGradientPaint(
                        0f,
                        0f,
                        WIDTH,
                        HEIGHT,
                        new float[] {0f, 0.5f, 1f},
                        new Color[] {
                            new Color(0x07, 0x09, 0x12),
                            new Color(0x0d, 0x13, 0x24),
                            new Color(0x07, 0x09, 0x10)
                        }));
        g.fillRect(0, 0, WIDTH, HEIGHT);
        fillGlow(
                g,
                WIDTH * 0.8f,
                180f,
                440f,
                new Color(245, 196, 81, 56),
                new Color(245, 196, 81, 0));
        fillGlow(
                g,
                140f,
                HEIGHT * 0.65f,
                420f,
                new Color(45, 212, 191, 36),
                new Color(45, 212, 191, 0));
        g.setColor(new Color(255, 255, 255, 9));
        g.setStroke(new BasicStroke(1f));
        for (int x = 60; x < WIDTH; x += 60) g.drawLine(x, 0, x, HEIGHT);
        for (int y = 60; y < HEIGHT; y += 60) g.drawLine(0, y, WIDTH, y);
        g.setColor(new Color(245, 196, 81, 89));
        g.setStroke(new BasicStroke(1.5f));
        g.draw(new RoundRectangle2D.Double(32, 32, WIDTH - 64, HEIGHT - 64, 56, 56));
    }

    private static void drawHeaderAndHeadline(Graphics2D g) {
        text(g, "AETERN", 76, 108, SANS, Font.BOLD, 28, GOLD);
        box(
                g,
                WIDTH - 296,
                76,
                220,
                42,
                42,
                new Color(245, 196, 81, 36),
                new Color(245, 196, 81, 115),
                1.5f);
        centered(g, "EXCLUSIVE INVITATION", WIDTH - 186, 102, SANS, Font.BOLD, 15, GOLD_LIGHT);
        text(g, "受邀开启机构级", 76, 220, SANS, Font.BOLD, 54, SLATE_50);
        text(g, "数字资产交易体验", 76, 290, SANS, Font.BOLD, 54, GOLD);
        text(g, "低延迟撮合 · 全产品线覆盖 · 透明资产托管", 76, 344, SANS, Font.PLAIN, 22, SLATE_400);
    }

    private static void drawPillars(Graphics2D g, String rateLabel) {
        String[][] pillars = {
            {"微秒级撮合", "Aeron 确定性核心引擎"},
            {"全产品矩阵", "现货 / 永续 / 交割 / 期权"},
            {"专属返佣", "最高 " + rateLabel + "% 手续费回馈"}
        };
        for (int i = 0; i < pillars.length; i++) {
            int x = 76 + i * 254, y = 398;
            box(
                    g,
                    x,
                    y,
                    236,
                    134,
                    32,
                    new Color(255, 255, 255, 10),
                    new Color(255, 255, 255, 26),
                    1f);
            text(g, pillars[i][0], x + 22, y + 52, SANS, Font.BOLD, 20, GOLD);
            text(g, pillars[i][1], x + 22, y + 92, SANS, Font.PLAIN, 16, SLATE_300);
        }
    }

    private static void drawInviteCodeCard(Graphics2D g, String inviteCode, long userId) {
        Paint grad =
                new GradientPaint(
                        76f,
                        584f,
                        new Color(245, 196, 81, 36),
                        WIDTH - 76f,
                        820f,
                        new Color(45, 212, 191, 20));
        box(g, 76, 584, WIDTH - 152, 236, 44, grad, new Color(245, 196, 81, 115), 1.5f);
        centered(g, "专属短邀请码", WIDTH / 2, 646, SANS, Font.PLAIN, 20, SLATE_300);
        centered(g, inviteCode, WIDTH / 2, 732, MONO, Font.BOLD, 66, Color.WHITE);
        centered(
                g,
                "邀请人 UID " + userId + " · 注册即享专属返佣权益",
                WIDTH / 2,
                784,
                SANS,
                Font.PLAIN,
                18,
                GOLD_LIGHT);
    }

    private static void drawBottomQrCard(Graphics2D g, String inviteLink, BufferedImage qrImage) {
        box(
                g,
                76,
                872,
                WIDTH - 152,
                404,
                48,
                new Color(15, 23, 42, 224),
                new Color(255, 255, 255, 31),
                1.2f);
        int qrX = 116, qrY = 950;
        g.setColor(Color.WHITE);
        g.fill(new RoundRectangle2D.Double(qrX - 14, qrY - 14, QR_SIZE + 28, QR_SIZE + 28, 36, 36));
        g.drawImage(qrImage, qrX, qrY, QR_SIZE, QR_SIZE, null);
        int tx = qrX + QR_SIZE + 48;
        text(g, "扫码加入 AETERN", tx, 1008, SANS, Font.BOLD, 30, SLATE_50);
        text(g, "使用手机相机或浏览器扫码", tx, 1054, SANS, Font.PLAIN, 20, SLATE_400);
        text(g, "直达专属邀请注册页面", tx, 1088, SANS, Font.PLAIN, 20, SLATE_400);
        g.setColor(new Color(45, 212, 191, 36));
        g.fill(new RoundRectangle2D.Double(tx, 1126, 360, 56, 24, 24));
        String clipped =
                inviteLink.length() > 36 ? inviteLink.substring(0, 33) + "..." : inviteLink;
        text(g, clipped, tx + 18, 1160, MONO, Font.PLAIN, 16, new Color(0x5e, 0xea, 0xd4));
    }

    private static void fillGlow(
            Graphics2D g, float cx, float cy, float r, Color inner, Color outer) {
        g.setPaint(
                new RadialGradientPaint(
                        new Point2D.Float(cx, cy),
                        r,
                        new float[] {0f, 1f},
                        new Color[] {inner, outer}));
        g.fillRect(0, 0, WIDTH, HEIGHT);
    }

    private static void box(
            Graphics2D g,
            double x,
            double y,
            double w,
            double h,
            double arc,
            Paint fill,
            Color stroke,
            float sw) {
        RoundRectangle2D rect = new RoundRectangle2D.Double(x, y, w, h, arc, arc);
        g.setPaint(fill);
        g.fill(rect);
        g.setColor(stroke);
        g.setStroke(new BasicStroke(sw));
        g.draw(rect);
    }

    private static void text(
            Graphics2D g, String s, int x, int y, String font, int style, int size, Color color) {
        g.setColor(color);
        g.setFont(new Font(font, style, size));
        g.drawString(s, x, y);
    }

    private static void centered(
            Graphics2D g, String s, int cx, int y, String font, int style, int size, Color color) {
        g.setColor(color);
        g.setFont(new Font(font, style, size));
        g.drawString(s, cx - g.getFontMetrics().stringWidth(s) / 2, y);
    }

    static String formatPercent(double value) {
        return !Double.isFinite(value) || value <= 0d
                ? "0"
                : BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }

    private static String pickFont(String... candidates) {
        try {
            Set<String> available =
                    new HashSet<>(
                            Arrays.asList(
                                    GraphicsEnvironment.getLocalGraphicsEnvironment()
                                            .getAvailableFontFamilyNames()));
            for (String c : candidates) if (available.contains(c)) return c;
        } catch (Throwable ignored) {
        }
        return candidates[candidates.length - 1];
    }
}
