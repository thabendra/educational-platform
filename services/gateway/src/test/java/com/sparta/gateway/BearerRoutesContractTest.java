package com.sparta.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

/**
 * GW-02's contract test: which routes the gateway checks. The route table comes from the contracts' security
 * (gen-gateway-routes.py: bearerAuth is bearer, uploadCredential upload; contract-checks.sh fails when the committed
 * table is not what the contracts make), and the jar holds that table. This pins the jar's table to the spec's
 * list, so a contract change can't open or close a route without the spec changing too.
 */
class BearerRoutesContractTest {

    static final RouteTable TABLE = RouteTable.load();

    @Test
    void theBearerRoutesAreExactlyTheSpecs() {
        assertThat(routesWith("bearer")).isEqualTo(new TreeMap<>(Map.of(
                "POST /v1/graphql", "graphql.graphql",
                "POST /v1/auth/logout", "account.logout",
                "POST /v1/auth/logout-all", "account.logoutAll",
                "POST /v1/uploads", "video.startUpload",
                "POST /v1/videos/{videoId}/delete", "video.deleteVideo",
                "POST /v1/videos/{videoId}/delete-again", "video.deleteVideoAgain",
                "POST /v1/videos/{videoId}/stream-access", "video.getStreamAccess",
                "GET /v1/notifications/stream", "notification.stream")));
    }

    @Test
    void theUploadCredentialRoutesAreTheOtherUploadOperations() {   // Video checks X-Upload-Token itself (A-12)
        assertThat(routesWith("upload").keySet()).containsExactlyInAnyOrder(
                "GET /v1/uploads/{uploadId}", "DELETE /v1/uploads/{uploadId}",
                "POST /v1/uploads/{uploadId}/complete", "POST /v1/uploads/{uploadId}/part-urls",
                "POST /v1/uploads/{uploadId}/pause", "POST /v1/uploads/{uploadId}/resume");
    }

    @Test
    void theRestIsPublicAndEveryRouteIsOneOfTheThree() {
        assertThat(TABLE.routes()).allSatisfy(route -> assertThat(route.auth()).isIn("bearer", "upload", "none"));
        assertThat(routesWith("none")).containsKeys("POST /v1/auth/login", "POST /v1/auth/refresh",
                "GET /.well-known/jwks.json", "GET /v1/chat/ws");   // the chat socket: Chat checks the first message
        assertThat(routesWith("none").keySet()).noneMatch(key -> key.contains("/v1/graphql")
                || key.contains("/logout") || key.endsWith("/v1/uploads"));
    }

    private static Map<String, String> routesWith(String auth) {
        return TABLE.routes().stream().filter(route -> route.auth().equals(auth))
                .flatMap(route -> route.methods().stream().map(method -> Map.entry(method + " " + route.path(), route.id())))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, (a, b) -> a, TreeMap::new));
    }
}
