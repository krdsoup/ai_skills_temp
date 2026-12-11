// This app is a Resource Server ONLY — it VERIFIES tokens, it does not ISSUE them. That is an architectural
// boundary, not a configuration choice, so it is pinned by tests rather than left as an assumption. Six things
// could silently cross it:
//   (1) the Authorization Server library returning to the classpath,
//   (2) a local JwtDecoder bean appearing, which switches verification to an in-process key,
//   (3) a form login reappearing, which makes the service chain stateful again,
//   (4) /platform/** falling open,
//   (5) the discovery document breaking — this is how an MCP client FINDS the Authorization Server, and it is
//       the contract most easily broken without anything else failing. Pinned at BOTH addresses (root and
//       path-appended) and through the 401's resource_metadata, because a strict client (VS Code) uses only the
//       path-appended one and a lenient one only the root,
//   (6) protean's worker bridge (/__bridge/invoke) falling open on the permitAll service chain — an anonymous
//       reflective call into any host bean.
//
// The whole test runs OFFLINE: no database, and the issuer need not be reachable (see props() below).
package com.example.i67ci;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ResourceServerOnlyTest {

    static final String ISSUER = "https://example-idp.invalid/realms/x";

    static final Path storeDir = Path.of("build", "test-rs-store-" + System.nanoTime());

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        // An ordinary external-issuer deployment. NOTE: this address does not have to resolve — Boot wraps the
        // decoder in a SupplierJwtDecoder that defers discovery until the first token, which is what lets this
        // test run offline. (A CLIENT behaves the opposite way: it discovers at startup and dies without the AS.)
        r.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> ISSUER);
        r.add("protean.mcp.authorization.resource", () -> "http://localhost:18094/platform/mcp");
        r.add("protean.mcp.authorization.authorization-servers[0]", () -> ISSUER);
        r.add("protean.module-store.dir", storeDir::toString);
        // If application.yml selects backend=jdbc, the store's startup reconcile hits the DataSource and drags a
        // live database into this test. Pinning filesystem keeps `./gradlew test` offline.
        r.add("protean.module-store.backend", () -> "filesystem");
    }

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    ApplicationContext context;

    @Test
    void authorizationServerLibraryIsNotOnTheClasspath() {
        // Deliberately stronger than asserting the beans are absent: absent beans can be switched back on, while
        // an absent library cannot. Re-adding spring-boot-starter-oauth2-authorization-server breaks this test.
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName(
                        "org.springframework.security.oauth2.server.authorization.client.RegisteredClient"),
                "the Authorization Server library is back on the classpath — this app must verify only");
    }

    @Test
    void bootUsesTheExternalIssuerDecoder() {
        // With no local JwtDecoder bean, Boot's @ConditionalOnMissingBean configuration builds the issuer-uri
        // decoder. A local decoder reappearing would silently move verification to an in-process key — the app
        // would then accept only tokens it minted itself.
        JwtDecoder decoder = this.context.getBean(JwtDecoder.class);
        assertTrue(decoder.getClass().getSimpleName().contains("Supplier"),
                "expected Boot's lazy issuer-uri decoder (SupplierJwtDecoder) but got: "
                        + decoder.getClass().getName());
    }

    @Test
    void authorizationServerEndpointsAreAbsent() {
        ResponseEntity<String> res = this.rest.postForEntity(
                "http://localhost:" + this.port + "/oauth2/token",
                new HttpEntity<>(new HttpHeaders()), String.class);
        // Exactly 404. A 401 would mean "exists but locked", which is not the same claim and must not pass.
        assertEquals(404, res.getStatusCode().value(),
                "the token endpoint must not exist (expected 404), got: "
                        + res.getStatusCode().value() + " / " + res.getBody());
    }

    @Test
    void authorizationServerMetadataIsAbsent() {
        // Both paths are checked: an embedded Authorization Server publishes oauth-authorization-server AND
        // openid-configuration, so checking one would pass a half-removed state.
        for (String path : new String[] { "/.well-known/oauth-authorization-server",
                "/.well-known/openid-configuration" }) {
            ResponseEntity<String> res = this.rest.getForEntity(
                    "http://localhost:" + this.port + path, String.class);
            assertEquals(404, res.getStatusCode().value(),
                    path + " must be 404 (no AS metadata here), got: "
                            + res.getStatusCode().value() + " / " + res.getBody());
        }
    }

    @Test
    void protectedResourceMetadataAdvertisesTheAuthorizationServer() {
        // How an MCP client finds the Authorization Server: it calls THIS app and is redirected outward by this
        // document. That is why a client config keeps pointing here even though tokens come from elsewhere.
        // It MUST answer 200 unauthenticated — requiring a token to learn where tokens come from is a deadlock.
        ResponseEntity<String> res = this.rest.getForEntity(
                "http://localhost:" + this.port + "/.well-known/oauth-protected-resource", String.class);

        assertEquals(200, res.getStatusCode().value(),
                "protected-resource metadata must be 200 unauthenticated: " + res.getBody());
        String body = res.getBody() == null ? "" : res.getBody();
        assertTrue(body.contains("\"" + ISSUER + "\""),
                "the advertised authorization_servers must match the configured issuer, got: " + body);
        // Fails when protean.mcp.authorization.scopes-supported was left at its [] default: SecurityConfig gates
        // on these three names, so a document that does not advertise them cannot be acted on by a client.
        assertTrue(body.contains("mcp.read") && body.contains("mcp.write") && body.contains("mcp.admin"),
                "the scope contract (mcp.read/write/admin) must be advertised, got: " + body);
    }

    @Test
    void pathAppendedMetadataNamesThisResource() {
        // RFC 9728 §3.1/§3.3: the document for http://host/platform/mcp lives at
        // /.well-known/oauth-protected-resource/platform/mcp, and its `resource` must equal the identifier the client
        // derived that URL from. VS Code tries this address first and REJECTS the root one (whose expected resource is
        // the bare origin) — without this document it never finds the Authorization Server.
        ResponseEntity<String> res = this.rest.getForEntity(
                "http://localhost:" + this.port + "/.well-known/oauth-protected-resource/platform/mcp", String.class);

        assertEquals(200, res.getStatusCode().value(),
                "path-appended protected-resource metadata must be 200 unauthenticated: " + res.getBody());
        String body = res.getBody() == null ? "" : res.getBody();
        assertTrue(body.contains("\"resource\":\"http://localhost:18094/platform/mcp\""),
                "the path-appended document must name exactly the resource it is published for, got: " + body);
        assertTrue(body.contains("\"" + ISSUER + "\""),
                "the path-appended document must advertise the same authorization server, got: " + body);
    }

    @Test
    void unauthenticatedMcpPointsAtItsMetadata() {
        // The MCP authorization spec's MUST (RFC 9728 §5.1): the 401 tells the client where the metadata is, so it
        // does not have to guess well-known addresses.
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> res = this.rest.exchange(
                "http://localhost:" + this.port + "/platform/mcp", HttpMethod.POST,
                new HttpEntity<>("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}", headers),
                String.class);

        assertEquals(401, res.getStatusCode().value(), "expected 401 without a token: " + res.getBody());
        String challenge = res.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE);
        assertEquals("Bearer resource_metadata=\"http://localhost:18094/.well-known/oauth-protected-resource/platform/mcp\"",
                challenge, "the Bearer challenge must carry resource_metadata");
    }

    @Test
    void thereIsNoLoginForm() {
        ResponseEntity<String> res = this.rest.getForEntity(
                "http://localhost:" + this.port + "/login", String.class);
        // Chain #2 is permitAll with nothing mapped at /login. A form appearing means the service plane became
        // stateful again (STATELESS broken).
        assertTrue(res.getBody() == null || !res.getBody().contains("name=\"password\""),
                "a login form appeared: " + res.getBody());
    }

    @Test
    void proteanWorkerBridgeIsClosed() throws Exception {
        // protean registers BridgeController (POST /__bridge/invoke) on every non-worker host; it reflectively
        // invokes any method of any host bean named in the body, and its own auth filter is opt-in (off by
        // default). Without SecurityConfig's deny, this exact request returns 200 {"result":"21",...} — an
        // anonymous Environment read.
        //
        // The bean must still EXIST, so that the 403 below proves the security rule refuses it — not merely that
        // a protean upgrade stopped registering the controller (that would let this test pass and then rot).
        //
        // [rpc-bridge] With protean.worker.rpc-bridge=true the deny is replaced by protean.bridge.auth-enabled=true:
        // then expect 401 from BridgeAuthFilter instead of 403, and keep the no-leak assertion.
        assertTrue(this.context.getBeanNamesForType(Class.forName("org.htcom.protean.bridge.BridgeController"))
                        .length > 0,
                "protean no longer registers BridgeController — revisit SecurityConfig's /__bridge/** rule");

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String invocation = "{\"iface\":\"org.springframework.core.env.Environment\",\"method\":\"getProperty\","
                + "\"argTypes\":[\"java.lang.String\"],\"args\":[\"java.version\"]}";
        for (String path : new String[] { "/__bridge/invoke", "/__bridge/invoke/" }) {
            ResponseEntity<String> res = this.rest.exchange(
                    "http://localhost:" + this.port + path, HttpMethod.POST,
                    new HttpEntity<>(invocation, headers), String.class);
            assertEquals(403, res.getStatusCode().value(),
                    path + " must be refused before it reaches protean's controller, got: "
                            + res.getStatusCode().value() + " / " + res.getBody());
            String body = res.getBody() == null ? "" : res.getBody();
            assertTrue(!body.contains(System.getProperty("java.version")) && !body.contains("at org."),
                    "the response leaked a property or a stack trace: " + body);
        }
    }

    @Test
    void controlPlaneIsStillProtected() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> res = this.rest.exchange(
                "http://localhost:" + this.port + "/platform/mcp", HttpMethod.POST,
                new HttpEntity<>("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}", headers),
                String.class);

        assertEquals(401, res.getStatusCode().value(),
                "the control plane must still require a Bearer token: " + res.getBody());
    }

    @Test
    void audienceIsBoundToTheResourceIdentifier() {
        // The issuer is SHARED — one Authorization Server signs for every resource server it fronts — so `iss`
        // alone never proves a token was meant for THIS app. A token obtained for some other resource would
        // otherwise open /platform/**, which compiles and hot-loads submitted source.
        //
        // This also pins that the two settings are ONE expression. Written as two literals, editing one leaves
        // the app booting happily while every request 401s, and that symptom does not look like a config typo.
        String resource = this.context.getEnvironment()
                .getProperty("protean.mcp.authorization.resource", "");
        String audience = this.context.getEnvironment()
                .getProperty("spring.security.oauth2.resourceserver.jwt.audiences", "");

        assertTrue(!audience.isBlank(),
                "audience validation is off — Boot reads an empty list as 'nothing to check', without an error");
        assertEquals(resource, audience,
                "aud must equal the resource identifier this app advertises (the AS must mint the same string)");
    }

    @Test
    void blankAudienceStopsTheApp() {
        // Unlike issuer-uri, a blank audience does not stop Boot: it quietly means "check nothing". That silence
        // is the entire risk, so the constructor rejects it. Called directly — no context needed.
        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> new SecurityConfig(ISSUER, ""),
                "booted with no audience — any token the issuer signed would open the RCE surface");
        assertTrue(thrown.getMessage().contains("audiences"),
                "the message must name the setting to fix. Actual: " + thrown.getMessage());

        // The other direction too: a good value must pass, or the guard blocks legitimate startup.
        new SecurityConfig(ISSUER, "http://localhost:18094/platform/mcp");
    }
}
