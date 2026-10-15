package io.hyperfoil.tools.h5m.svc;

import io.hyperfoil.tools.h5m.cli.CliProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/**
 * Runs {@link ValueServiceTest} against SQLite (the same pattern as
 * {@link NodeServiceSqliteTest}): the aligned-values queries have
 * per-dialect SQL (DISTINCT ON vs GROUP BY), and the earliest-value
 * dedup rule must hold on both backends.
 */
@QuarkusTest
@TestProfile(CliProfile.class)
public class ValueServiceSqliteTest extends ValueServiceTest{}
