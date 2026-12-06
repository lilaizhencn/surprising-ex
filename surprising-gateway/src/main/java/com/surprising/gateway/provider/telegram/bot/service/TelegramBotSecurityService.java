package com.surprising.gateway.provider.telegram.bot.service;

import com.surprising.gateway.provider.auth.service.SensitiveActionVerificationService;
import com.surprising.gateway.provider.support.Sha256Digests;
import com.surprising.gateway.provider.telegram.bot.model.*;
import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.*;
import com.surprising.gateway.provider.telegram.bot.repository.TelegramBotSecurityRepository;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import org.springframework.stereotype.Service;

@Service
public class TelegramBotSecurityService {
    private final TelegramBotSecurityRepository repository;
    private final SensitiveActionVerificationService verificationService;

    public TelegramBotSecurityService(
            TelegramBotSecurityRepository repository,
            SensitiveActionVerificationService verificationService) {
        this.repository = repository;
        this.verificationService = verificationService;
    }

    public TelegramSecuritySettings getSettings(long userId) {
        return repository
                .findSettings(userId)
                .orElseGet(() -> TelegramSecuritySettings.defaultFor(userId));
    }

    public void updateSecurityMode(long userId, TelegramSecurityMode mode) {
        Guards.rejectStateIf(
                mode == TelegramSecurityMode.TRADE_PASSWORD && !getSettings(userId).hasTradePin(),
                "请先设置 6 位交易密码，再启用交易密码验证模式");
        repository.upsertMode(userId, mode, Instant.now());
    }

    public void updatePreferredLanguage(long userId, String languageCode) {
        if (Guards.hasText(languageCode))
            repository.upsertLanguage(userId, languageCode.trim(), Instant.now());
    }

    public void setTradePin(long userId, String pin) {
        Guards.rejectIf(!isSixDigits(pin), "交易密码必须为 6 位纯数字");
        repository.upsertTradePin(userId, hashPin(userId, pin), Instant.now());
    }

    public boolean verifyPin(long userId, String pin) {
        if (!isSixDigits(pin)) return false;
        return repository
                .findTradePinHash(userId)
                .map(expected -> Sha256Digests.constantTimeEquals(hashPin(userId, pin), expected))
                .orElse(false);
    }

    public boolean verifyActionSecurity(long userId, String sceneCode, String credential) {
        return switch (getSettings(userId).securityMode()) {
            case CONFIRM_ONLY -> true;
            case TRADE_PASSWORD -> verifyPin(userId, credential);
            case OTP_VERIFY ->
                    isSixDigits(credential)
                            && (verificationService.verify(
                                            userId, sceneCode, credential, null, Instant.now())
                                    || verificationService.verify(
                                            userId, sceneCode, null, credential, Instant.now()));
        };
    }

    private static boolean isSixDigits(String s) {
        return s != null && s.matches("^\\d{6}$");
    }

    private static String hashPin(long userId, String pin) {
        return Sha256Digests.base64Url("surprising:tg:pin:" + userId + ":" + pin);
    }
}
