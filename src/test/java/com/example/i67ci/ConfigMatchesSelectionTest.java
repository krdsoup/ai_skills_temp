// Verifies the generated application.yml matches the capabilities selected when this sample was scaffolded.
// It loads application.yml from the classpath and asserts the chosen keys — it does NOT start the
// server (no port bind, no DB), so it is safe to run anywhere with `./gradlew test`.
package com.example.i67ci;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class ConfigMatchesSelectionTest {

    /** Loads application.yml and flattens it to dotted keys (e.g. protean.mcp.enabled → value). */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> config() {
        try (InputStream in = ConfigMatchesSelectionTest.class.getResourceAsStream("/application.yml")) {
            assertNotNull(in, "application.yml must be on the classpath");
            Map<String, Object> root = new Yaml().load(in);
            Map<String, Object> flat = new HashMap<>();
            flatten("", root, flat);
            return flat;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static void flatten(String prefix, Map<String, Object> node, Map<String, Object> out) {
        for (Map.Entry<String, Object> e : node.entrySet()) {
            String key = prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey();
            if (e.getValue() instanceof Map) {
                flatten(key, (Map<String, Object>) e.getValue(), out);
            } else {
                out.put(key, e.getValue());
            }
        }
    }

    @Test
    void configMatchesSelection() {
        Map<String, Object> cfg = config();
        assertEquals("worker", cfg.get("protean.isolation.mode"));
        assertEquals(true, cfg.get("protean.mcp.enabled"));
        assertEquals("http://${SERVER_HOST:localhost}:${SERVER_PORT:18094}/platform/mcp",
                cfg.get("protean.mcp.authorization.resource"));
        assertEquals(java.util.List.of("${OAUTH_ISSUER_URI}"),
                cfg.get("protean.mcp.authorization.authorization-servers"));
        assertEquals(java.util.List.of("mcp.read", "mcp.write", "mcp.admin"),
                cfg.get("protean.mcp.authorization.scopes-supported"));
        assertEquals(java.util.List.of("header"), cfg.get("protean.mcp.authorization.bearer-methods-supported"));
        assertEquals("jdbc", cfg.get("protean.module-store.backend"));
        assertEquals(true, cfg.get("protean.bridge.auth-enabled"));
        assertEquals(true, cfg.get("protean.worker.db.auto-provision"));
        assertEquals("mysql", cfg.get("protean.worker.db.dialect"));
        assertEquals("${WORKER_DB_ADMIN_URL:jdbc:mysql://localhost:3306/?sslMode=REQUIRED}",
                cfg.get("protean.worker.db.admin-url"));
        assertEquals("protean_admin", cfg.get("protean.worker.db.admin-username"));
        // A generated throwaway that must match init/00-provision-admin.sql — asserted as written.
        assertEquals("${WORKER_DB_ADMIN_PASSWORD:HfyXLjm9tAffLvBJxiodTYwE}", cfg.get("protean.worker.db.admin-password"));
        assertEquals(java.util.List.of("tenant_a"), cfg.get("protean.worker.db.scopes"));
    }

    @Test
    void selectedFragmentsPresent() {
        assertDoesNotThrow(() -> Class.forName("com.example.i67ci.SecurityConfig"));          // secured MCP
        assertDoesNotThrow(() -> Class.forName("com.example.i67ci.support.BaseService"));     // common-support
    }

    /**
     * Module-facing host classpath. A module deploys as SOURCE and RuntimeCompiler builds its classpath from
     * java.class.path, so anything a module imports must resolve on the HOST classpath. Without this test a missing
     * jar is invisible until the FIRST DEPLOY, where it surfaces as a module compile error long after the app
     * started cleanly.
     *
     * <p>{@code Class.forName} rather than a ClassLoader walk on purpose: it resolves against this test's runtime
     * classpath, which is the same axis the runtime module compiler will see.
     */
    @Test
    void moduleFacingDependenciesResolvable() {
        assertDoesNotThrow(() -> Class.forName("org.springframework.web.bind.annotation.RestController")); // rest_mvc
    }
}
