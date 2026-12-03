package com.surprising.risk.provider.controller;

import com.surprising.trading.api.utils.Guards;
import com.surprising.risk.api.model.RiskApiModels.LiquidationCandidateQueryResponse;
import com.surprising.risk.provider.service.RiskService;
import com.surprising.risk.provider.model.RiskRuleModels.RiskRuleResponse;
import com.surprising.risk.provider.model.RiskRuleModels.RiskRuleUpdateCommand;
import com.surprising.risk.provider.model.RiskRuleModels.RiskRulesResponse;
import com.surprising.risk.provider.service.RiskAeronGateway.RiskScanControlConflictException;
import org.springframework.http.HttpStatus;
import com.surprising.realtime.api.exception.ReadViewUnavailableException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/admin/risk")
public class AdminRiskController {

    private final RiskService riskService;

    public AdminRiskController(RiskService riskService) {
        this.riskService = riskService;
    }

    @GetMapping("/rules")
    public RiskRulesResponse rules(
            @RequestHeader(value = "X-Admin-User-Id", required = false) String adminUserId) {
        requireAdmin(adminUserId);
        return riskService.riskRules();
    }

    @PostMapping("/rules/{ruleCode}")
    public RiskRuleResponse updateRule(
            @RequestHeader(value = "X-Admin-User-Id", required = false) String adminUserId,
            @PathVariable String ruleCode,
            @RequestBody RiskRuleUpdateCommand request) {
        try {
            return riskService.updateRiskRule(RiskRequestBinding.ruleCode(ruleCode), requireAdmin(adminUserId), RiskRequestBinding.command(request));
        } catch (RiskScanControlConflictException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @GetMapping("/liquidation-candidates")
    public LiquidationCandidateQueryResponse liquidationCandidates(
            @RequestHeader(value = "X-Admin-User-Id", required = false) String adminUserId,
            @RequestParam(value = "status", defaultValue = "NEW") String status,
            @RequestParam(value = "limit", defaultValue = "100") int limit,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "sort", required = false) String sort) {
        requireAdmin(adminUserId);
        try {
            return riskService.liquidationCandidates(RiskRequestBinding.candidates(status, limit, cursor, sort));
        } catch (ReadViewUnavailableException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    private String requireAdmin(String adminUserId) {
        if (Guards.isBlank(adminUserId)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "admin user header is required");
        }
        return adminUserId.trim();
    }
}
