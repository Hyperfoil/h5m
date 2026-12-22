package io.hyperfoil.tools.h5m.api;

import java.time.Instant;
import io.hyperfoil.tools.jjq.mapper.JqMapped;

/**
 * API key metadata. The {@code rawKey} field is only populated in the response
 * from the create endpoint — this is the only time the raw key is displayed.
 * List responses set {@code rawKey} to {@code null}.
 */
@JqMapped
public record ApiKey(
        long id,
        String owner,
        String description,
        Instant createdAt,
        Instant lastUsedAt,
        boolean revoked,
        boolean expired,
        String rawKey
) {}
