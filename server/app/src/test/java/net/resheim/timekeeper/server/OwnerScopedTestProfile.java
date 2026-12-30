package net.resheim.timekeeper.server;

import java.util.Map;

import io.quarkus.test.junit.QuarkusTestProfile;

/**
 * One Quarkus startup for tests that create fresh owners and only access
 * their records. Keep tests that require an empty instance, shared test
 * tokens, provider-specific databases or global settings on separate profiles.
 */
public final class OwnerScopedTestProfile implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
        return Map.of("quarkus.datasource.jdbc.url", "jdbc:h2:mem:owner_scoped_tests");
    }
}
