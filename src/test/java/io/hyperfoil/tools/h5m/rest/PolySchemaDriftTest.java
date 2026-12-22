package io.hyperfoil.tools.h5m.rest;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.hyperfoil.tools.h5m.api.node.EDivisiveConfig;
import io.hyperfoil.tools.h5m.api.node.FixedThresholdConfig;
import io.hyperfoil.tools.h5m.api.node.NodeConfiguration;
import io.hyperfoil.tools.h5m.api.node.RelativeDifferenceConfig;
import io.hyperfoil.tools.h5m.api.node.StdDevAnomalyConfig;
import io.hyperfoil.tools.h5m.api.notification.AuthHeaderSecret;
import io.hyperfoil.tools.h5m.api.notification.EmailConfig;
import io.hyperfoil.tools.h5m.api.notification.GitHubIssueConfig;
import io.hyperfoil.tools.h5m.api.notification.NotificationConfiguration;
import io.hyperfoil.tools.h5m.api.notification.NotificationSecret;
import io.hyperfoil.tools.h5m.api.notification.SlackConfig;
import io.hyperfoil.tools.h5m.api.notification.TokenSecret;
import io.hyperfoil.tools.h5m.api.notification.WebhookConfig;
import io.hyperfoil.tools.jjq.mapper.JqMapper;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.quarkus.test.junit.QuarkusTest;

/**
 * The OpenAPI spec is the versioned API contract; the mapper is the runtime.
 * This test pins them together: every discriminator value and every
 * {@code oneOf} entry in the served spec must bind through {@link JqMapper}
 * to the schema it names (issue Hyperfoil/jjq#151). Drift in either
 * direction — a renamed wire value, a forgotten mapping, an unmapped
 * variant — fails here instead of reaching clients.
 */
@QuarkusTest
class PolySchemaDriftTest {

    private static final JqMapper MAPPER = JqMapper.create();

    private static JqValue schemas;

    @BeforeEach
    void fetchSpecOnce() {
        if (schemas != null) return;
        String json = given()
                .accept("application/json")
                .when().get("/q/openapi")
                .then()
                .statusCode(200)
                .extract().asString();
        schemas = JqValues.parse(json).getField("components").getField("schemas");
        assertTrue(schemas instanceof JqObject, "spec must carry components.schemas");
    }

    private static JqValue schema(String name) {
        JqValue schema = schemas.getField(name);
        assertTrue(schema instanceof JqObject, "spec must define schema " + name);
        return schema;
    }

    /** Wire value to $ref tail of a discriminator mapping. */
    private static Map<String, String> discriminatorMapping(JqValue family) {
        JqValue mapping = family.getField("discriminator").getField("mapping");
        assertTrue(mapping instanceof JqObject,
                "family must declare a discriminator mapping: " + family.toJsonString());
        var result = new LinkedHashMap<String, String>();
        JqObject obj = (JqObject) mapping;
        for (int i = 0; i < obj.size(); i++) {
            String ref = obj.get(obj.keyAt(i)).stringValue();
            result.put(obj.keyAt(i), ref.substring(ref.lastIndexOf('/') + 1));
        }
        return result;
    }

    /** $ref tails of a oneOf list. */
    private static List<String> oneOf(JqValue family) {
        JqValue list = family.getField("oneOf");
        assertTrue(list instanceof io.hyperfoil.tools.jjq.value.JqArray,
                "family must declare oneOf: " + family.toJsonString());
        var result = new ArrayList<String>();
        io.hyperfoil.tools.jjq.value.JqArray arr = (io.hyperfoil.tools.jjq.value.JqArray) list;
        for (int i = 0; i < arr.size(); i++) {
            String ref = arr.get(i).getField("$ref").stringValue();
            result.add(ref.substring(ref.lastIndexOf('/') + 1));
        }
        return result;
    }

    private static void assertBinds(String json, Class<?> family, Class<?> expected) {
        Object bound = MAPPER.fromJqValue(JqValues.parse(json), family);
        assertEquals(expected, bound.getClass(), "wire binds the wrong variant: " + json);
    }

    @Test
    void notificationConfigurationMatchesSpec() {
        JqValue family = schema("NotificationConfiguration");
        assertEquals("method",
                family.getField("discriminator").getField("propertyName").stringValue());
        assertEquals(
                Map.of("EMAIL", "EmailConfig",
                        "GITHUB_ISSUE", "GitHubIssueConfig",
                        "SLACK", "SlackConfig",
                        "WEBHOOK", "WebhookConfig"),
                discriminatorMapping(family));

        assertBinds("{\"method\":\"EMAIL\",\"to\":[\"a@x.y\"],\"subject\":\"hi\"}",
                NotificationConfiguration.class, EmailConfig.class);
        assertBinds("{\"method\":\"GITHUB_ISSUE\",\"owner\":\"o\",\"repo\":\"r\",\"title\":\"t\",\"labels\":[\"l\"]}",
                NotificationConfiguration.class, GitHubIssueConfig.class);
        assertBinds("{\"method\":\"SLACK\",\"channel\":\"#ops\"}",
                NotificationConfiguration.class, SlackConfig.class);
        assertBinds("{\"method\":\"WEBHOOK\",\"url\":\"https://x/hook\"}",
                NotificationConfiguration.class, WebhookConfig.class);

        // The field value survives the round-trip (no injected discriminator).
        JqValue back = MAPPER.toJqValue(MAPPER.fromJqValue(
                JqValues.parse("{\"method\":\"SLACK\",\"channel\":\"#ops\"}"), NotificationConfiguration.class));
        assertEquals("SLACK", back.getField("method").stringValue());
    }

    @Test
    void notificationSecretMatchesSpec() {
        JqValue family = schema("NotificationSecret");
        assertEquals(
                Map.of("SLACK", "TokenSecret",
                        "GITHUB_ISSUE", "TokenSecret",
                        "WEBHOOK", "AuthHeaderSecret"),
                discriminatorMapping(family));

        assertBinds("{\"method\":\"SLACK\",\"token\":\"t\"}", NotificationSecret.class, TokenSecret.class);
        assertBinds("{\"method\":\"GITHUB_ISSUE\",\"token\":\"t\"}", NotificationSecret.class, TokenSecret.class);
        assertBinds("{\"method\":\"WEBHOOK\",\"authHeader\":\"h\"}",
                NotificationSecret.class, AuthHeaderSecret.class);

        // EMAIL has no secret variant and a missing method is not a default.
        assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class, () -> MAPPER.fromJqValue(
                JqValues.parse("{\"method\":\"EMAIL\",\"token\":\"t\"}"), NotificationSecret.class));
        assertThrows(io.hyperfoil.tools.jjq.mapper.JqMapperException.class, () -> MAPPER.fromJqValue(
                JqValues.parse("{\"token\":\"t\"}"), NotificationSecret.class));
    }

    @Test
    void nodeConfigurationMatchesSpec() {
        JqValue family = schema("NodeConfiguration");
        assertEquals(
                java.util.Set.of("FixedThresholdConfig", "RelativeDifferenceConfig",
                        "StdDevAnomalyConfig", "EDivisiveConfig"),
                new java.util.HashSet<>(oneOf(family)));

        assertBinds("{\"windowLen\":50,\"maxPvalue\":0.001,\"minMagnitude\":0.0,\"maxSeriesLength\":500}",
                NodeConfiguration.class, EDivisiveConfig.class);
        assertBinds("{\"windowSize\":20,\"deviations\":2.0,\"direction\":\"BOTH\",\"minDataPoints\":10}",
                NodeConfiguration.class, StdDevAnomalyConfig.class);
        assertBinds("{\"filter\":\"MEAN\",\"threshold\":0.5,\"window\":10,\"minPrevious\":5}",
                NodeConfiguration.class, RelativeDifferenceConfig.class);
        assertBinds("{\"min\":1.0,\"max\":2.0}", NodeConfiguration.class, FixedThresholdConfig.class);
    }
}
