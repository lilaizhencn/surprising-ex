package com.surprising.gateway.provider.auth.support;

import com.surprising.gateway.provider.content.model.ContentLocale;
import com.surprising.gateway.provider.legal.exception.LegalProblem;
import com.surprising.gateway.provider.legal.exception.LegalProblem.Kind;
import com.surprising.gateway.provider.legal.model.LegalModels.Acceptance;
import com.surprising.trading.api.utils.Guards;
import java.util.*;

/** Compact auth wire field: revisionId:locale,revisionId:locale. IDs stay exact int64 values. */
public final class LegalAcceptanceHeader {
    public static final String NAME = "X-Legal-Acceptance";
    private static final java.util.regex.Pattern REVISION_ID_PATTERN =
            java.util.regex.Pattern.compile("[1-9][0-9]{0,18}");

    private LegalAcceptanceHeader() {}

    public static List<Acceptance> parse(String header) {
        if (Guards.isBlank(header)) return List.of();
        if (header.length() > 512) throw invalid();
        String[] parts = header.split(",", -1);
        if (parts.length > 10) throw invalid();
        var values = new ArrayList<Acceptance>();
        var ids = new HashSet<Long>();
        for (String part : parts) {
            String[] fields = part.trim().split(":", -1);
            if (fields.length != 2
                    || !REVISION_ID_PATTERN.matcher(fields[0]).matches()
                    || fields[1].isBlank()) throw invalid();
            try {
                long id = Long.parseLong(fields[0]);
                if (!ids.add(id)) throw invalid();
                values.add(new Acceptance(id, ContentLocale.require(fields[1]).code()));
            } catch (IllegalArgumentException invalid) {
                throw invalid();
            }
        }
        return List.copyOf(values);
    }

    private static LegalProblem invalid() {
        return new LegalProblem(Kind.INVALID, "Invalid legal acknowledgement header.");
    }
}
