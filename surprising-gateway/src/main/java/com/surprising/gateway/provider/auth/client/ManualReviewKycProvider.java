package com.surprising.gateway.provider.auth.client;

import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.trading.api.utils.Guards;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class ManualReviewKycProvider implements KycProvider {
    @Override
    public String code() {
        return "SELF";
    }

    @Override
    public KycProviderSession start(
            long userId, KycSubmissionRequest request, List<KycDocument> documents) {
        Guards.rejectIf(Guards.isEmpty(documents), "manual KYC review requires uploaded documents");
        return new KycProviderSession(code(), null, null, null, "PENDING", false);
    }
}
