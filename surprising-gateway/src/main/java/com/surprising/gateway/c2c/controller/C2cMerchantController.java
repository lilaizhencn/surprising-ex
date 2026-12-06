package com.surprising.gateway.c2c.controller;

import static com.surprising.gateway.c2c.controller.C2cControllers.*;

import com.surprising.gateway.c2c.model.*;
import com.surprising.gateway.c2c.model.C2cModels.*;
import com.surprising.gateway.c2c.service.*;
import com.surprising.gateway.c2c.utils.C2cMoney;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1")
@ConditionalOnProperty(name = "surprising.c2c.enabled", havingValue = "true")
public class C2cMerchantController {
    public record Deposit(UUID requestId, String policyRevision, C2cVerification verification) {}

    public record Policy(String revision, String asset, String amount, String reason) {}

    private final C2cMerchantBondService bonds;
    private final C2cAccessService access;
    private final C2cAdminAccessService admin;
    private final ObjectMapper json;
    private final C2cAdminRequestBinding requestBinding;

    public C2cMerchantController(
            C2cMerchantBondService bonds,
            C2cAccessService access,
            C2cAdminAccessService admin,
            ObjectMapper json,
            C2cAdminRequestBinding requestBinding) {
        this.bonds = bonds;
        this.access = access;
        this.admin = admin;
        this.json = json;
        this.requestBinding = requestBinding;
    }

    @GetMapping("/c2c/me/merchant-bond")
    public Map<String, Object> mine(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam(required = false) UUID requestId) {
        return bonds.mine(access.user(auth).userId(), requestId);
    }

    @PostMapping("/c2c/me/merchant-bond")
    public Map<String, Object> deposit(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestBody Deposit input) {
        var user = access.user(auth);
        require(input.requestId() != null, "请保留原质押请求号");
        var codes = C2cVerification.orEmpty(input.verification());
        return bonds.deposit(
                user,
                auth,
                new C2cBondDeposit(
                        input.requestId(),
                        version(input.policyRevision(), false, "请提供十进制版本字符串"),
                        codes.emailCode(),
                        codes.totpCode()));
    }

    @PostMapping("/c2c/me/merchant-bonds/{id}/withdraw")
    public Map<String, Object> withdraw(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id) {
        return bonds.withdraw(access.user(auth), id);
    }

    @GetMapping("/admin/c2c/merchant-bond-policy")
    public Map<String, Object> policy(
            @RequestHeader(value = "Authorization", required = false) String auth) {
        admin.read(auth, false);
        return bonds.policy();
    }

    @PutMapping("/admin/c2c/merchant-bond-policy")
    public Map<String, Object> configure(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestBody byte[] body,
            HttpServletRequest http) {
        return audited(
                admin,
                requestBinding,
                auth,
                http,
                body,
                req -> {
                    var in = readJson(json, body, Policy.class, "质押政策资料不完整");
                    require(in.asset() != null && in.asset().matches("[A-Z0-9]{2,20}"), "质押币种格式无效");
                    requireAdminReason(in.reason());
                    return bonds.configure(
                            auth,
                            req,
                            body,
                            new C2cBondPolicyChange(
                                    version(in.revision(), true, "请提供十进制版本字符串"),
                                    in.asset(),
                                    C2cMoney.decimal(in.amount())));
                });
    }
}
