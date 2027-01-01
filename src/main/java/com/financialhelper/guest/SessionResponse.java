package com.financialhelper.guest;

import java.util.UUID;

// GET /api/v1/session
public record SessionResponse(
        boolean guest,
        boolean authenticated,
        UUID accountId,
        String provider
) {
}
