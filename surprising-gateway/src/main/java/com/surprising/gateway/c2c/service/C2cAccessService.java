package com.surprising.gateway.c2c.service;

import com.surprising.gateway.c2c.exception.C2cProblem;
import com.surprising.gateway.c2c.model.C2cModels.C2cMarket;
import com.surprising.gateway.c2c.repository.*;
import com.surprising.gateway.provider.auth.model.AuthModels.JwtPrincipal;
import com.surprising.gateway.provider.auth.repository.GatewayUserRepository;
import com.surprising.gateway.provider.auth.service.*;
import com.surprising.gateway.provider.product.GatewayProductServices;
import com.surprising.gateway.provider.support.Sha256Digests;
import com.surprising.product.api.ProductLine;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;

/** 本人身份、KYC、风险保护期和当前登录会话的资金验证共同构成 C2C 准入。 */
@Service
public class C2cAccessService {
    private final AuthService auth;
    private final ComplianceService compliance;
    private final SensitiveActionVerificationService security;
    private final C2cProfileRepository profiles;
    private final C2cSecurityGrantRepository grants;
    private final GatewayUserRepository users;
    private final TransactionTemplate verification;
    private final C2cMarketService markets;
    private final GatewayProductServices products;

    public C2cAccessService(
            AuthService auth,
            ComplianceService compliance,
            SensitiveActionVerificationService security,
            C2cProfileRepository profiles,
            C2cSecurityGrantRepository grants,
            GatewayUserRepository users,
            PlatformTransactionManager transactions,
            C2cMarketService markets,
            GatewayProductServices products) {
        this.markets = markets;
        this.products = products;
        this.auth = auth;
        this.compliance = compliance;
        this.security = security;
        this.profiles = profiles;
        this.grants = grants;
        this.users = users;
        verification = new TransactionTemplate(transactions);
        verification.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void requireNewTrading() {
        markets.requireOpen();
        if (!products.enabled().contains(ProductLine.SPOT))
            throw C2cProblem.unavailable("现货资金服务尚未就绪，请稍后查询原请求");
    }

    public JwtPrincipal user(String authorization) {
        try {
            return auth.authenticateBearer(authorization);
        } catch (IllegalArgumentException failure) {
            throw new C2cProblem(
                    C2cProblem.Reason.AUTHENTICATION_REQUIRED, "C2C_AUTH_REQUIRED", "请先登录有效账户");
        } catch (IllegalStateException failure) {
            throw C2cProblem.forbidden("账户当前不可使用 C2C");
        }
    }

    public void requireTrading(JwtPrincipal user, C2cMarket market) {
        requireTrading(user.userId(), user.status(), market);
    }

    private void requireTrading(long userId, String status, C2cMarket market) {
        if (!"NORMAL".equals(status)) throw C2cProblem.conflict("账户当前不能进行 C2C 交易");
        compliance.requireWithdrawalEligibility(userId);
        if (market.requireKyc()) {
            var kyc = compliance.kyc(userId);
            if (kyc == null
                    || !"VERIFIED".equals(kyc.status())
                    || (kyc.expiresAt() != null && !kyc.expiresAt().isAfter(Instant.now())))
                throw C2cProblem.conflict("请先完成有效身份认证");
        }
    }

    public void requireCounterparty(long userId, C2cMarket market) {
        var user = users.find(userId).orElseThrow(() -> C2cProblem.conflict("交易对手不可用"));
        requireTrading(userId, user.status(), market);
    }

    public void verifyFunds(
            JwtPrincipal user, String authorization, String emailCode, String totpCode) {
        String tokenHash = Sha256Digests.hex(authorization);
        boolean accepted =
                Boolean.TRUE.equals(
                        verification.execute(transaction -> {
                            // 与验证设置修改串行，防止旧 TTL 在修改并清空凭据后重新插入长效凭据。
                            int ttl =
                                    profiles.verificationMinutesWithShareLock(user.userId())
                                            .orElse(0);
                            if (ttl > 0 && grants.active(user.userId(), tokenHash)) return true;
                            if (!security.verify(
                                    user.userId(),
                                    "WITHDRAWAL",
                                    emailCode,
                                    totpCode,
                                    Instant.now())) return false;
                            if (ttl > 0)
                                grants.save(
                                        user.userId(),
                                        tokenHash,
                                        Instant.now().plusSeconds(ttl * 60L));
                            return true;
                        }));
        // 失败次数与验证码消费独立提交，不能被后续业务事务的回滚撤销。
        if (!accepted) throw C2cProblem.conflict("请完成邮箱与已绑定验证器的安全验证");
    }

    public void verifySettings(JwtPrincipal user, String emailCode, String totpCode) {
        boolean accepted =
                Boolean.TRUE.equals(
                        verification.execute(transaction ->
                                security.verify(
                                        user.userId(),
                                        "SECURITY_SETTINGS",
                                        emailCode,
                                        totpCode,
                                        Instant.now())));
        if (!accepted) throw C2cProblem.conflict("请完成本次安全设置验证");
    }
}
