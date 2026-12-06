package com.surprising.gateway.c2c.controller;

import static com.surprising.gateway.c2c.controller.C2cControllers.*;

import com.surprising.gateway.c2c.model.*;
import com.surprising.gateway.c2c.model.C2cModels.*;
import com.surprising.gateway.c2c.service.*;
import com.surprising.gateway.c2c.utils.C2cMoney;
import java.text.Normalizer;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/c2c")
@ConditionalOnProperty(name = "surprising.c2c.enabled", havingValue = "true")
public class C2cMeController {
    public record Settings(
            String revision,
            String nickname,
            boolean receiveStrangers,
            int verificationMinutes,
            C2cVerification verification) {}

    public record MerchantApplication(
            String revision, String application, String targetFiat, String targetAsset) {
        public MerchantApplication(String revision, String application) {
            this(revision, application, null, null);
        }
    }

    public record UnblockAppeal(String reason) {}

    public record QuickReply(UUID replyId, String text) {}

    public record Report(UUID reportId, String targetUserId, UUID orderId, String reason) {}

    public record Alert(
            UUID alertId,
            String revision,
            UUID marketId,
            String side,
            String targetPrice,
            boolean enabled) {}

    public record ReadNotifications(String throughId) {}

    private static final List<Map<String, String>> HELP_ITEMS =
            List.of(
                    Map.of(
                            "title",
                            "如何购买？",
                            "text",
                            "选择广告和收款方式，核对金额后下单。按订单当时的收款资料使用本人账户转账，再确认已付款。"),
                    Map.of(
                            "title",
                            "如何出售？",
                            "text",
                            "先设置并审核本人实名收款账号。下单时数字资产进入托管，核对实际到账后再完成安全验证并放币。"),
                    Map.of(
                            "title",
                            "平台是否代扣法币？",
                            "text",
                            "C2C 法币转账由双方在站外完成。确认已付款或上传凭证不会自动认定到账，也不会自动放币。"),
                    Map.of(
                            "title",
                            "付款超时怎么办？",
                            "text",
                            "付款窗口结束后不要继续转账。已付款但出现争议时，保留凭证并发起订单申诉或联系客服。"),
                    Map.of("title", "何时可以取消？", "text", "买方可取消尚未确认付款的订单。已付款订单不自动退款，需双方核对或由申诉流程处理。"),
                    Map.of(
                            "title",
                            "如何保护验证信息？",
                            "text",
                            "验证码只填写在平台安全验证表单，不在聊天中提供给交易对手。放币前以实际账户到账为准。"));
    private final C2cAccessService access;
    private final C2cProfileService profiles;

    public C2cMeController(C2cAccessService access, C2cProfileService profiles) {
        this.access = access;
        this.profiles = profiles;
    }

    @GetMapping("/me")
    public Map<String, Object> me(
            @RequestHeader(value = "Authorization", required = false) String auth) {
        return profiles.me(access.user(auth));
    }

    @PutMapping("/me")
    public Map<String, Object> update(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestBody Settings req) {
        var user = access.user(auth);
        var nickname = text(req.nickname(), 2, 40, "昵称");
        require(
                nickname.codePoints()
                        .noneMatch(c ->
                                Character.isISOControl(c)
                                        || Character.getType(c) == Character.FORMAT),
                "昵称不能包含控制字符");
        require(Set.of(0, 5, 15, 30).contains(req.verificationMinutes()), "请选择始终、5、15 或 30 分钟验证");
        return profiles.update(
                user,
                ver(req.revision()),
                nickname,
                req.receiveStrangers(),
                req.verificationMinutes(),
                req.verification());
    }

    @PostMapping("/me/merchant-application")
    public Map<String, Object> apply(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestBody MerchantApplication req) {
        return profiles.applyMerchant(
                access.user(auth),
                ver(req.revision()),
                text(req.application(), 10, 2000, "商家申请资料"),
                req.targetFiat(),
                req.targetAsset());
    }

    @PostMapping("/me/unblock-appeal")
    public Map<String, Object> unblockAppeal(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestBody UnblockAppeal req) {
        return profiles.submitUnblockAppeal(
                access.user(auth), text(req.reason(), 5, 1000, "申请解除原因"));
    }

    @GetMapping("/me/quick-replies")
    public Map<String, Object> quickReplies(
            @RequestHeader(value = "Authorization", required = false) String auth) {
        return Map.of("items", profiles.quickReplies(access.user(auth).userId()));
    }

    @PostMapping("/me/quick-replies")
    public Map<String, Object> quickReply(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestBody QuickReply req) {
        return profiles.saveReply(
                access.user(auth).userId(), req.replyId(), text(req.text(), 1, 1000, "快捷回复"));
    }

    @DeleteMapping("/me/quick-replies/{id}")
    public Map<String, Object> deleteReply(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id) {
        profiles.deleteReply(access.user(auth).userId(), id);
        return Map.of("deleted", true);
    }

    @GetMapping("/me/relations")
    public Map<String, Object> relations(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam String kind,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        var user = access.user(auth);
        requireRelation(kind);
        requirePage(limit, offset, 100, "分页参数无效");
        return profiles.relations(user.userId(), kind, limit, offset);
    }

    @PutMapping("/me/relations/{kind}/{userId}")
    public Map<String, Object> relation(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable String kind,
            @PathVariable long userId) {
        return setRelation(auth, kind, userId, true);
    }

    @DeleteMapping("/me/relations/{kind}/{userId}")
    public Map<String, Object> removeRelation(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable String kind,
            @PathVariable long userId) {
        return setRelation(auth, kind, userId, false);
    }

    @PostMapping("/me/reports")
    public Map<String, Object> report(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestBody Report req) {
        var user = access.user(auth);
        long target = ver(req.targetUserId());
        require(target > 0, "用户编号无效");
        return Map.of(
                "reportId",
                profiles.report(
                                user.userId(),
                                req.reportId(),
                                target,
                                req.orderId(),
                                text(req.reason(), 5, 2000, "举报原因"))
                        .toString());
    }

    @GetMapping("/me/reports")
    public Map<String, Object> reports(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        var user = access.user(auth);
        requirePage(limit, offset, 100, "分页参数无效");
        return profiles.reports(user.userId(), limit, offset);
    }

    @GetMapping("/me/price-alerts")
    public Map<String, Object> alerts(
            @RequestHeader(value = "Authorization", required = false) String auth) {
        return Map.of("items", profiles.alerts(access.user(auth).userId()));
    }

    @PostMapping("/me/price-alerts")
    public Map<String, Object> alert(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestBody Alert req) {
        var user = access.user(auth);
        require(req.marketId() != null, "请选择预警市场");
        var side = choice(C2cOfferFilter.Side.class, req.side(), "预警方向无效");
        var target = C2cMoney.decimal(req.targetPrice());
        require(target.scale() <= 18, "预警价格精度无效");
        return Map.of(
                "alertId",
                profiles.saveAlert(
                                user.userId(),
                                req.alertId(),
                                ver(req.revision()),
                                req.marketId(),
                                side,
                                target,
                                req.enabled())
                        .toString());
    }

    @DeleteMapping("/me/price-alerts/{id}")
    public Map<String, Object> deleteAlert(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id) {
        profiles.deleteAlert(access.user(auth).userId(), id);
        return Map.of("deleted", true);
    }

    @GetMapping("/me/notifications")
    public Map<String, Object> notifications(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam(required = false) String beforeId,
            @RequestParam(defaultValue = "30") int limit) {
        var user = access.user(auth);
        requirePage(limit, 0, 100, "分页参数无效");
        return profiles.notifications(
                user.userId(), beforeId == null ? null : ver(beforeId), limit);
    }

    @PostMapping("/me/notifications/read")
    public Map<String, Object> read(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestBody ReadNotifications req) {
        profiles.readNotifications(access.user(auth).userId(), ver(req.throughId()));
        return Map.of("read", true);
    }

    @GetMapping("/help")
    public Map<String, Object> help() {
        return Map.of("items", HELP_ITEMS);
    }

    private Map<String, Object> setRelation(
            String auth, String kind, long userId, boolean enabled) {
        var user = access.user(auth);
        requireRelation(kind);
        require(userId > 0, "用户编号无效");
        profiles.relation(user.userId(), userId, kind, enabled);
        return Map.of("enabled", enabled);
    }

    private static String text(String value, int min, int max, String label) {
        String s =
                value == null
                        ? ""
                        : Normalizer.normalize(
                                value.trim().replace("\r\n", "\n"), Normalizer.Form.NFKC);
        require(
                s.length() >= min
                        && s.length() <= max
                        && s.codePoints()
                                .noneMatch(
                                        c -> Character.isISOControl(c) && c != '\n' && c != '\t'),
                label + "长度或格式无效");
        return s;
    }

    private static void requireRelation(String kind) {
        require(kind != null && Set.of("FOLLOW", "BLOCK").contains(kind), "关系类型无效");
    }

    private static long ver(String value) {
        return version(value, true, "版本或游标必须为十进制字符串");
    }
}
