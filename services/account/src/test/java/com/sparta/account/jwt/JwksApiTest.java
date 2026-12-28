package com.sparta.account.jwt;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import com.sparta.platform.testing.ApiTest;

import io.restassured.response.Response;

/**
 * GET /.well-known/jwks.json through HTTP (ACC-01 AC-2; the spec's api, contract and security tests): the public keys
 * of NEXT, CURRENT and PREVIOUS, nothing private, cacheable for 300 s, the contract's Jwks schema.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=true",
        "spring.grpc.server.port=0",
        "SPRING_DATASOURCE_PASSWORD=set-by-service-connection",
})
@Testcontainers
class JwksApiTest {

    static final Set<String> PRIVATE_PARTS = Set.of("d", "p", "q", "dp", "dq", "qi", "oth");

    @Container
    @ServiceConnection
    static PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");

    static final KeyPair K1 = TestKeys.pair(2048);
    static final KeyPair K2 = TestKeys.pair(2048);
    static final KeyPair K3 = TestKeys.pair(2048);
    static final Map<String, Object> NEXT = TestKeys.entry("NEXT", K1, true);
    static final Map<String, Object> CURRENT = TestKeys.entry("CURRENT", K2, true);
    static final Map<String, Object> PREVIOUS = TestKeys.entry("PREVIOUS", K3, true);   // between steps 2 and 3
    static final Path FILE = file();

    @DynamicPropertySource
    static void signingKeys(DynamicPropertyRegistry registry) {
        registry.add("sparta.account.jwt.key-set-file", FILE::toString);
    }

    @LocalServerPort
    int port;

    @Autowired
    KeySetLoader loader;

    @BeforeEach
    void allThreeKeys() throws IOException {
        Files.writeString(FILE, TestKeys.json(NEXT, CURRENT, PREVIOUS));
        loader.refresh();
    }

    @Test
    @ApiTest("getJwks")
    void listsTheThreePublicKeysCacheableFor300Seconds() {   // AC-2
        Response reply = given().port(port).get("/.well-known/jwks.json");   // no token: public

        reply.then().statusCode(200).contentType("application/jwk-set+json")
                .header("Cache-Control", "public, max-age=300");
        assertThat(reply.headers().getValues("Cache-Control")).as("the platform's no-store is replaced")
                .containsExactly("public, max-age=300");
        List<Map<String, Object>> keys = reply.jsonPath().getList("keys");
        assertThat(keys).extracting(key -> key.get("kid"))
                .containsExactly(NEXT.get("kid"), CURRENT.get("kid"), PREVIOUS.get("kid"));
        for (Map<String, Object> key : keys) {
            assertThat(key.keySet()).containsExactlyInAnyOrder("kty", "n", "e", "kid", "alg", "use");
            assertThat(key).containsEntry("kty", "RSA").containsEntry("alg", "RS256").containsEntry("use", "sig");
        }
    }

    @Test
    void matchesTheJwksSchemaOfTheContract() {   // contract test
        String body = given().port(port).get("/.well-known/jwks.json").then().statusCode(200).extract().asString();

        Set<ValidationMessage> problems = JwksSchema.SCHEMA.validate(read(body));
        assertThat(problems).as(body).isEmpty();
    }

    @Test
    void noPrivateKeyMaterialInTheReply() throws Exception {   // security test: PREVIOUS still has its private key
        String body = given().port(port).get("/.well-known/jwks.json").then().statusCode(200).extract().asString();

        JsonNode reply = read(body);
        for (JsonNode key : reply.get("keys")) {
            assertThat(fieldNames(key)).doesNotContainAnyElementsOf(PRIVATE_PARTS);
        }
        assertThat(body).doesNotContain("PRIVATE KEY").doesNotContain("MII");
    }

    @Test
    void aRefreshedSetIsServedAtOnce() throws IOException {   // rotation step 3: PREVIOUS removed at the next rotation
        Map<String, Object> promoted = new HashMap<>(NEXT);
        promoted.put("state", "CURRENT");
        Map<String, Object> retired = new HashMap<>(CURRENT);
        retired.put("state", "PREVIOUS");
        Files.writeString(FILE, TestKeys.json(promoted, retired));
        loader.refresh();

        List<String> kids = given().port(port).get("/.well-known/jwks.json").then().statusCode(200)
                .extract().jsonPath().getList("keys.kid");
        assertThat(kids).containsExactly((String) NEXT.get("kid"), (String) CURRENT.get("kid"));
    }

    @Test
    void otherMethodsAreRefused() {
        given().port(port).post("/.well-known/jwks.json").then().statusCode(405);
    }

    // ---------- helpers ----------

    private static Path file() {
        try {
            Path file = Files.createTempFile("account-jwks", ".json");
            file.toFile().deleteOnExit();
            Files.writeString(file, TestKeys.json(NEXT, CURRENT, PREVIOUS));
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static JsonNode read(String body) {
        try {
            return new ObjectMapper().readTree(body);
        } catch (IOException e) {
            throw new AssertionError("not JSON: " + body, e);
        }
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new HashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    /** components.schemas.Jwks of contracts/openapi/account-api.yaml. */
    static final class JwksSchema {
        static final JsonSchema SCHEMA = load();

        private static JsonSchema load() {
            Path contract = Path.of(System.getProperty("sparta.contracts.dir"), "openapi", "account-api.yaml");
            try {
                JsonNode api = new YAMLMapper().readTree(contract.toFile());
                ObjectNode jwks = api.path("components").path("schemas").path("Jwks").deepCopy();
                assertThat(api.at("/paths/~1.well-known~1jwks.json/get/responses/200/content")
                        .has("application/jwk-set+json")).as("the contract's media type").isTrue();
                jwks.put("$schema", "https://json-schema.org/draft/2020-12/schema");
                return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(jwks);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
