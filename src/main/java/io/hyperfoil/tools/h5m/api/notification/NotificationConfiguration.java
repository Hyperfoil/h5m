package io.hyperfoil.tools.h5m.api.notification;

import io.hyperfoil.tools.h5m.api.NotificationMethod;
import org.eclipse.microprofile.openapi.annotations.media.DiscriminatorMapping;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

import io.hyperfoil.tools.jjq.mapper.JqSubtype;
import io.hyperfoil.tools.jjq.mapper.JqType;

/**
 * Plugin-specific configuration for a notification channel.
 * <p>
 * A discriminated union: every variant carries a {@code method} property holding its
 * {@link NotificationMethod}, which is the single source of truth for the channel's
 * method. The {@code method} discriminator lets OpenAPI clients generate a narrowed
 * tagged union.
 */
@Schema(
        description = "Plugin-specific notification configuration; the 'method' property selects the variant",
        discriminatorProperty = "method",
        discriminatorMapping = {
                @DiscriminatorMapping(value = "EMAIL", schema = EmailConfig.class),
                @DiscriminatorMapping(value = "GITHUB_ISSUE", schema = GitHubIssueConfig.class),
                @DiscriminatorMapping(value = "SLACK", schema = SlackConfig.class),
                @DiscriminatorMapping(value = "WEBHOOK", schema = WebhookConfig.class),
        },
        oneOf = { EmailConfig.class, GitHubIssueConfig.class, SlackConfig.class, WebhookConfig.class })
@JqType(discriminator = "method", existingProperty = true, mappings = {
        @JqSubtype(value = "EMAIL", type = EmailConfig.class),
        @JqSubtype(value = "GITHUB_ISSUE", type = GitHubIssueConfig.class),
        @JqSubtype(value = "SLACK", type = SlackConfig.class),
        @JqSubtype(value = "WEBHOOK", type = WebhookConfig.class)
})
public sealed interface NotificationConfiguration
        permits EmailConfig, GitHubIssueConfig, SlackConfig, WebhookConfig {

    /** The notification method this configuration is for; serialized as the {@code method} discriminator. */
    NotificationMethod method();
}
