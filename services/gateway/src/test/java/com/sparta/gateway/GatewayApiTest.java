package com.sparta.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.sparta.platform.testing.ApiTest;

import io.restassured.specification.RequestSpecification;

/**
 * The API through the gateway (GW-01 tests.api, PLT-09 @ApiTest coverage): every REST operation of the contracts,
 * sent with REST Assured as a client would, reaches its service (a WireMock stub, A-30) with the same method, path,
 * body and credentials, and the service's reply comes back. Routing only: the token checks are GW-02's, which owns
 * these operations' access tests (access_by in the spec).
 *
 * <p>The operations are written out below (from contracts/openapi/*.yaml); {@link #theListIsEveryHttpRouteOfTheTable}
 * keeps them equal to the route table and to the @ApiTest annotations.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayApiTest {

    static final WireMockServer STUB = new WireMockServer(wireMockConfig().dynamicPort());
    static final String ID = "0193ab00-0000-7000-8000-000000000001";

    @DynamicPropertySource
    static void targets(DynamicPropertyRegistry registry) {
        STUB.start();
        for (String target : List.of("account", "video", "graphql", "chat", "notification")) {
            registry.add("sparta.gateway.targets." + target, () -> "http://localhost:" + STUB.port());
        }
    }

    @AfterAll
    static void stopStub() {
        STUB.stop();
    }

    @LocalServerPort
    int port;

    @org.springframework.beans.factory.annotation.Autowired
    JwksKeys keys;

    @BeforeEach
    void reset() {
        STUB.resetAll();
        STUB.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(201)
                .withHeader("Content-Type", "application/json").withBody("{\"from\":\"the service\"}")));
        TestTokens.serveKeys(STUB, keys);
    }

    @ApiTest("getJwks")
    @ApiTest("login")
    @ApiTest("logout")
    @ApiTest("logoutAll")
    @ApiTest("refresh")
    @ApiTest("graphql")
    @ApiTest("acceptInvite")
    @ApiTest("inspectInvite")
    @ApiTest("startPasswordReset")
    @ApiTest("completePasswordReset")
    @ApiTest("resendPasswordResetCode")
    @ApiTest("verifyPasswordReset")
    @ApiTest("startSignup")
    @ApiTest("resendSignupCode")
    @ApiTest("verifySignup")
    @ApiTest("startUpload")
    @ApiTest("cancelUpload")
    @ApiTest("getUpload")
    @ApiTest("completeUpload")
    @ApiTest("getPartUrls")
    @ApiTest("pauseUpload")
    @ApiTest("resumeUpload")
    @ApiTest("deleteVideo")
    @ApiTest("deleteVideoAgain")
    @ApiTest("getStreamAccess")
    @ParameterizedTest(name = "{0}: {1} {2}")
    @CsvSource({
            "getJwks, GET, /.well-known/jwks.json, none",
            "login, POST, /v1/auth/login, none",
            "logout, POST, /v1/auth/logout, bearer",
            "logoutAll, POST, /v1/auth/logout-all, bearer",
            "refresh, POST, /v1/auth/refresh, none",
            "graphql, POST, /v1/graphql, bearer",
            "acceptInvite, POST, /v1/invites/accept, none",
            "inspectInvite, POST, /v1/invites/inspect, none",
            "startPasswordReset, POST, /v1/password-resets, none",
            "completePasswordReset, POST, /v1/password-resets/{resetId}/complete, none",
            "resendPasswordResetCode, POST, /v1/password-resets/{resetId}/resend, none",
            "verifyPasswordReset, POST, /v1/password-resets/{resetId}/verify, none",
            "startSignup, POST, /v1/signups, none",
            "resendSignupCode, POST, /v1/signups/{signupId}/resend, none",
            "verifySignup, POST, /v1/signups/{signupId}/verify, none",
            "startUpload, POST, /v1/uploads, bearer",
            "cancelUpload, DELETE, /v1/uploads/{uploadId}, upload",
            "getUpload, GET, /v1/uploads/{uploadId}, upload",
            "completeUpload, POST, /v1/uploads/{uploadId}/complete, upload",
            "getPartUrls, POST, /v1/uploads/{uploadId}/part-urls, upload",
            "pauseUpload, POST, /v1/uploads/{uploadId}/pause, upload",
            "resumeUpload, POST, /v1/uploads/{uploadId}/resume, upload",
            "deleteVideo, POST, /v1/videos/{videoId}/delete, bearer",
            "deleteVideoAgain, POST, /v1/videos/{videoId}/delete-again, bearer",
            "getStreamAccess, POST, /v1/videos/{videoId}/stream-access, bearer"
    })
    void theOperationReachesItsServiceAndTheReplyComesBack(String operationId, String method, String path, String auth) {
        String concrete = path.replaceAll("\\{[^}]+}", ID);
        String body = method.equals("GET") || method.equals("DELETE") ? null : "{\"operation\":\"" + operationId + "\"}";
        RequestSpecification request = given().port(port).header("X-Request-Id", ID);
        if (body != null) {
            request.contentType("application/json").body(body);
        }
        String bearer = TestTokens.bearer();
        switch (auth) {   // credentials pass through untouched; GW-02 checks the bearer token first
            case "bearer" -> request.header("Authorization", bearer);
            case "upload" -> request.header("X-Upload-Token", "an-upload-token");
            default -> { }
        }

        request.when().request(method, concrete)
                .then().statusCode(201).header("X-Request-Id", ID).body("from", equalTo("the service"));

        List<LoggedRequest> seen = StubCalls.requests(STUB);
        assertThat(seen).as(operationId).singleElement().satisfies(r -> {
            assertThat(r.getMethod().getName()).isEqualTo(method);
            assertThat(r.getUrl()).isEqualTo(concrete);
            assertThat(r.getBodyAsString()).isEqualTo(body == null ? "" : body);
            assertThat(r.getHeader("X-Request-Id")).isEqualTo(ID);
            if (auth.equals("bearer")) {
                assertThat(r.getHeader("Authorization")).isEqualTo(bearer);
                assertThat(r.getHeader("X-User-Id")).isEqualTo(TestTokens.USER.toString());
                assertThat(r.getHeader("X-Role")).isEqualTo("CUSTOMER");
            } else {
                assertThat(r.containsHeader("X-User-Id")).isFalse();
            }
            if (auth.equals("upload")) {
                assertThat(r.getHeader("X-Upload-Token")).isEqualTo("an-upload-token");
            }
        });
    }

    @Test
    void theListIsEveryHttpRouteOfTheTable() throws Exception {
        Method test = GatewayApiTest.class.getDeclaredMethod("theOperationReachesItsServiceAndTheReplyComesBack",
                String.class, String.class, String.class, String.class);
        List<String> listed = Arrays.stream(test.getAnnotation(CsvSource.class).value())
                .map(row -> row.split(",")[0].strip()).sorted().toList();
        List<String> annotated = Arrays.stream(test.getAnnotationsByType(ApiTest.class)).map(ApiTest::value).sorted()
                .toList();
        List<String> routes = RouteTable.load().routes().stream().filter(r -> r.kind().equals("http"))
                .map(r -> r.id().substring(r.id().indexOf('.') + 1)).sorted().collect(Collectors.toList());

        assertThat(listed).hasSize(25).isEqualTo(routes);
        assertThat(annotated).isEqualTo(routes);
        for (RouteTable.Route route : RouteTable.load().routes()) {
            if (route.kind().equals("http")) {
                String id = route.id().substring(route.id().indexOf('.') + 1);
                assertThat(Arrays.asList(test.getAnnotation(CsvSource.class).value()))
                        .contains(id + ", " + route.methods().getFirst() + ", " + route.path() + ", " + route.auth());
            }
        }
    }
}
