package io.hyperfoil.tools.h5m.api.notification;

import io.hyperfoil.tools.h5m.api.NotificationMethod;
import org.eclipse.microprofile.openapi.annotations.media.DiscriminatorMapping;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

import io.hyperfoil.tools.jjq.mapper.JqSubtype;
import io.hyperfoil.tools.jjq.mapper.JqType;

/**
 * Secret configuration for a notification plugin (API tokens, auth headers).
 * <p>
 * Secrets are write-only: they are accepted on create/update but are never
 * serialized back from the server in read responses. The {@code ApiMapper}
 * never maps the entity's secret data into {@code NotificationChannel}, so
 * secrets cannot leak through the API by construction.
 * <p>
 * A discriminated union keyed on the same {@link NotificationMethod} {@code method} as
 * the configuration: {@code SLACK} and {@code GITHUB_ISSUE} carry a {@link TokenSecret},
 * {@code WEBHOOK} an {@link AuthHeaderSecret}. Email has no secret.
 */
@Schema(
        description = "Plugin-specific secret; the 'method' property selects the variant (never returned from the server)",
        discriminatorProperty = "method",
        discriminatorMapping = {
                @DiscriminatorMapping(value = "SLACK", schema = TokenSecret.class),
                @DiscriminatorMapping(value = "GITHUB_ISSUE", schema = TokenSecret.class),
                @DiscriminatorMapping(value = "WEBHOOK", schema = AuthHeaderSecret.class),
        },
        oneOf = { TokenSecret.class, AuthHeaderSecret.class })
@JqType(discriminator = "method", existingProperty = true, mappings = {
        @JqSubtype(value = "SLACK", type = TokenSecret.class),
        @JqSubtype(value = "GITHUB_ISSUE", type = TokenSecret.class),
        @JqSubtype(value = "WEBHOOK", type = AuthHeaderSecret.class)
})
public sealed interface NotificationSecret permits TokenSecret, AuthHeaderSecret {

    /** The notification method this secret is for; serialized as the {@code method} discriminator. */
    NotificationMethod method();
}
