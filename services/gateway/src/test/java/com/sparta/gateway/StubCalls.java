package com.sparta.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;

import java.util.List;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

/**
 * What the gateway sent a stub service, less its own fetches of Account's JWKS (GW-02): one stub stands in for
 * every target, Account included, and the key cache fetches from it on its own timer.
 */
final class StubCalls {

    private StubCalls() {
    }

    static List<LoggedRequest> requests(WireMockServer stub) {
        return stub.findAll(anyRequestedFor(anyUrl())).stream().filter(r -> !isKeyFetch(r)).toList();
    }

    static List<ServeEvent> events(WireMockServer stub) {
        return stub.getAllServeEvents().stream().filter(e -> !isKeyFetch(e.getRequest())).toList();
    }

    private static boolean isKeyFetch(LoggedRequest request) {   // not a client's GET of the JWKS route
        return JwksKeys.USER_AGENT.equals(request.getHeader("User-Agent"));
    }
}
