package com.surprising.gateway.provider.service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/** 身份认证过期邮件模板（兼容主流邮件客户端的内联样式 HTML + 纯文本兜底）。 */
public final class KycExpirationEmailTemplate {
    private static final DateTimeFormatter UTC_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private KycExpirationEmailTemplate() {}

    public static String subject() {
        return "【AETERN】您的身份认证已过期，请尽快重新提交认证 / Identity Verification Expired";
    }

    public static String html(String displayName, Instant expiresAt, String verifyUrl) {
        String safeName = escapeHtml(displayName == null || displayName.isBlank() ? "尊贵的用户" : displayName);
        String expiryText = expiresAt == null ? "已过期" : UTC_FORMAT.format(expiresAt);
        String safeUrl = escapeHtml(verifyUrl);
        return """
                <!DOCTYPE html>
                <html lang="zh-CN">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
                  <title>AETERN Identity Verification Expired</title>
                </head>
                <body style="margin:0;padding:0;background-color:#050608;font-family:-apple-system,BlinkMacSystemFont,'Inter','PingFang SC','Segoe UI',Roboto,sans-serif;color:#e4e4e7;">
                  <table role="presentation" width="100%%" cellspacing="0" cellpadding="0" style="background-color:#050608;padding:32px 16px;">
                    <tr>
                      <td align="center">
                        <table role="presentation" width="100%%" cellspacing="0" cellpadding="0" style="max-width:580px;background-color:#111114;border:1px solid #27272a;border-radius:16px;overflow:hidden;">
                          <tr>
                            <td style="padding:24px 28px;border-bottom:1px solid #27272a;background:linear-gradient(135deg,#0d111a 0%%,#111114 100%%);">
                              <table role="presentation" width="100%%" cellspacing="0" cellpadding="0">
                                <tr>
                                  <td style="font-size:20px;font-weight:700;letter-spacing:-0.4px;color:#ffffff;">AETERN</td>
                                  <td align="right">
                                    <span style="display:inline-block;padding:4px 10px;border-radius:999px;background-color:rgba(245,158,11,0.16);border:1px solid rgba(245,158,11,0.38);color:#fbbf24;font-size:12px;font-weight:600;">身份认证已过期</span>
                                  </td>
                                </tr>
                              </table>
                            </td>
                          </tr>
                          <tr>
                            <td style="padding:28px;">
                              <p style="margin:0 0 14px;font-size:15px;color:#ffffff;font-weight:600;">您好，%s：</p>
                              <p style="margin:0 0 18px;font-size:14px;line-height:1.7;color:#d4d4d8;">
                                您在 AETERN 提交的身份认证证件已于 <strong style="color:#fbbf24;">%s</strong> 到期。为满足合规要求并保障您的账户与资金安全，请尽快重新提交有效的身份认证资料。
                              </p>
                              <table role="presentation" width="100%%" cellspacing="0" cellpadding="0" style="background-color:#18181c;border:1px solid #27272a;border-radius:12px;margin:0 0 22px;">
                                <tr>
                                  <td style="padding:16px 18px;">
                                    <p style="margin:0 0 8px;font-size:13px;font-weight:600;color:#ffffff;">影响说明</p>
                                    <p style="margin:0 0 6px;font-size:13px;line-height:1.6;color:#a1a1aa;">• 认证更新完成前，您的<strong style="color:#e4e4e7;">充值与提现</strong>功能将暂时受限。</p>
                                    <p style="margin:0;font-size:13px;line-height:1.6;color:#a1a1aa;">• 您账户内现有资产完全安全，提交最新证件并通过审核后将立即恢复全部功能。</p>
                                  </td>
                                </tr>
                              </table>
                              <table role="presentation" cellspacing="0" cellpadding="0" style="margin:0 0 22px;">
                                <tr>
                                  <td style="border-radius:10px;background:linear-gradient(135deg,#00c6ff 0%%,#6366f1 100%%);">
                                    <a href="%s" style="display:inline-block;padding:12px 26px;font-size:14px;font-weight:600;color:#ffffff;text-decoration:none;">立即重新提交身份认证</a>
                                  </td>
                                </tr>
                              </table>
                              <p style="margin:0 0 8px;font-size:12px;line-height:1.6;color:#71717a;">
                                Your identity verification expired on %s. Deposit and withdrawal functions are temporarily paused until your updated documents are verified.
                              </p>
                              <p style="margin:0;font-size:12px;line-height:1.6;color:#71717a;">
                                如果按钮无法点击，请复制以下链接至浏览器打开：<br />
                                <a href="%s" style="color:#38bdf8;word-break:break-all;">%s</a>
                              </p>
                            </td>
                          </tr>
                          <tr>
                            <td style="padding:18px 28px;border-top:1px solid #27272a;background-color:#0b0b0e;font-size:11px;line-height:1.6;color:#71717a;">
                              安全提示：AETERN 绝不会通过邮件向您索要登录密码、短信/邮箱验证码或谷歌动态口令。如非本人操作，请及时联系官方客服。
                            </td>
                          </tr>
                        </table>
                      </td>
                    </tr>
                  </table>
                </body>
                </html>
                """.formatted(safeName, expiryText, safeUrl, expiryText, safeUrl, safeUrl);
    }

    public static String plainText(String displayName, Instant expiresAt, String verifyUrl) {
        String name = displayName == null || displayName.isBlank() ? "User" : displayName;
        String expiryText = expiresAt == null ? "expired" : UTC_FORMAT.format(expiresAt);
        return "您好 "
                + name
                + "，您的 AETERN 身份认证证件已于 "
                + expiryText
                + " 过期。认证更新前，充值与提现功能将暂时受限，现有资产完全安全。请访问以下链接重新提交认证："
                + verifyUrl;
    }

    private static String escapeHtml(String value) {
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
