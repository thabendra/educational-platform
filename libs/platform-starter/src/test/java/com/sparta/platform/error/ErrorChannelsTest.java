package com.sparta.platform.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import com.sparta.platform.TestApplication;
import com.sparta.platform.core.error.ErrorCode;
import com.sparta.platform.core.error.GraphqlErrorMapper;
import com.sparta.platform.core.error.GrpcErrorMapper;
import com.sparta.platform.core.error.SpartaException;
import com.sparta.platform.core.error.WebSocketErrorMapper;
import com.sparta.platform.testing.ErrorSchema;

import graphql.ExecutionResult;
import graphql.GraphQL;
import graphql.GraphqlErrorBuilder;
import graphql.execution.DataFetcherExceptionHandler;
import graphql.execution.DataFetcherExceptionHandlerResult;
import graphql.schema.idl.RuntimeWiring;
import graphql.schema.idl.SchemaGenerator;
import graphql.schema.idl.SchemaParser;

import io.grpc.BindableService;
import io.grpc.CallOptions;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.web.servlet.MockMvc;

import tools.jackson.databind.json.JsonMapper;

/**
 * CON-03 AC-5: SpartaException(RATE_LIMITED, details {retryAfterSec: 30}) goes out over REST, GraphQL, gRPC and
 * WebSocket with the same code each time; REST has Retry-After: 30, GraphQL extensions.details.retryAfterSec is 30.
 * Each reply is also checked against its contract: the Error schema of common.yaml, GraphQLError of bff-api.yaml,
 * and the error message of chat-websocket.yaml.
 */
@SpringBootTest(classes = {TestApplication.class, ErrorChannelsTest.Service.class}, properties = {
        "spring.grpc.server.port=0",
        "spring.grpc.server.inprocess.name=" + ErrorChannelsTest.SERVER,
})
@AutoConfigureMockMvc
class ErrorChannelsTest {

    static final String SERVER = "sparta-error-channels-test";
    private static final String ID = "0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d";
    private static final ObjectMapper JSON2 = new ObjectMapper();   // the schema validator's JSON trees
    private static final JsonMapper JSON = JsonMapper.builder().build();   // what the services write with

    /** A gRPC method by hand, no .proto: text in, text out. */
    static final MethodDescriptor<String, String> CALL = MethodDescriptor.<String, String>newBuilder()
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName("test.Channels/Call")
            .setRequestMarshaller(new Text())
            .setResponseMarshaller(new Text())
            .build();

    @Autowired
    MockMvc mvc;

    static SpartaException rateLimited() {
        return new SpartaException(ErrorCode.RATE_LIMITED, null, Map.of("retryAfterSec", 30));
    }

    @Test
    void restHasTheCodeAndRetryAfter() throws Exception {
        String body = mvc.perform(get("/t/rate-limited").header("X-Request-Id", ID))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "30"))
                .andExpect(jsonPath("$.error.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.error.details.retryAfterSec").value(30))
                .andReturn().getResponse().getContentAsString();

        ErrorSchema.assertValid(body);
    }

    @Test
    void graphqlHasTheCodeAndRetryAfterSecInExtensions() {
        DataFetcherExceptionHandler toCatalogue = params -> {
            var error = params.getException() instanceof SpartaException e
                    ? GraphqlErrorMapper.toError(e, params.getPath().toList(), ID)
                    : GraphqlErrorMapper.toError(new SpartaException(ErrorCode.INTERNAL_ERROR), List.of(), ID);
            return CompletableFuture.completedFuture(DataFetcherExceptionHandlerResult.newResult()
                    .error(GraphqlErrorBuilder.newError().message(error.message()).path(error.path())
                            .extensions(error.extensions()).build())
                    .build());
        };
        var schema = new SchemaGenerator().makeExecutableSchema(
                new SchemaParser().parse("type Query { hello: String, ok: String }"),
                RuntimeWiring.newRuntimeWiring().type("Query", q -> q
                        .dataFetcher("hello", env -> {
                            throw rateLimited();
                        })
                        .dataFetcher("ok", env -> "fine")).build());

        ExecutionResult result = GraphQL.newGraphQL(schema).defaultDataFetcherExceptionHandler(toCatalogue).build()
                .execute("{ hello ok }");

        JsonNode reply = JSON2.valueToTree(result.toSpecification());
        JsonNode error = reply.path("errors").path(0);
        assertThat(error.path("extensions").path("code").asText()).isEqualTo("RATE_LIMITED");
        assertThat(error.path("extensions").path("details").path("retryAfterSec").asInt()).isEqualTo(30);
        assertThat(error.path("path").toString()).isEqualTo("[\"hello\"]");
        assertThat(reply.path("data").path("ok").asText()).isEqualTo("fine");   // partial results (A-10)
        assertValid(Contracts.GRAPHQL_ERROR, error);
    }

    @Test
    void grpcHasTheCodeAndTheDetails() throws InterruptedException {
        ManagedChannel channel = InProcessChannelBuilder.forName(SERVER).build();
        try {
            ClientCalls.blockingUnaryCall(channel, CALL, CallOptions.DEFAULT, "x");
            throw new AssertionError("the call should have failed");
        } catch (StatusRuntimeException e) {
            assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
            SpartaException back = GrpcErrorMapper.toException(e);
            assertThat(back.code()).isEqualTo(ErrorCode.RATE_LIMITED);
            assertThat(back.details()).containsEntry("retryAfterSec", 30);
        } finally {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void theWebSocketFrameHasTheCodeAndAnswersTheRequest() throws Exception {
        UUID ref = UUID.fromString("0190f5c2-1d2e-7a3b-8c4d-000000000001");

        JsonNode frame = JSON2.readTree(JSON.writeValueAsString(WebSocketErrorMapper.toFrame(rateLimited(), ref, ID)));

        assertThat(frame.path("type").asText()).isEqualTo("error");
        assertThat(frame.path("ref").asText()).isEqualTo(ref.toString());
        assertThat(frame.path("payload").path("code").asText()).isEqualTo("RATE_LIMITED");
        assertThat(frame.path("payload").path("details").path("retryAfterSec").asInt()).isEqualTo(30);
        assertThat(frame.path("payload").path("message").asText()).isEqualTo(ErrorCode.RATE_LIMITED.message());
        assertValid(Contracts.WEBSOCKET_ERROR, frame);
    }

    @Test
    void aWebSocketFrameAnsweringNoMessageHasNoRef() throws Exception {
        JsonNode frame = JSON2.readTree(JSON.writeValueAsString(
                WebSocketErrorMapper.toFrame(new SpartaException(ErrorCode.AUTH_REQUIRED), null, ID)));

        assertThat(frame.has("ref")).isFalse();
        assertThat(frame.path("payload").has("details")).isFalse();
        assertValid(Contracts.WEBSOCKET_ERROR, frame);
    }

    private static void assertValid(JsonSchema schema, JsonNode value) {
        var problems = schema.validate(value);
        assertThat(problems).as("%s\ndoes not match its contract: %s", value,
                problems.stream().map(ValidationMessage::getMessage).collect(Collectors.joining("; "))).isEmpty();
    }

    /** A gRPC method that fails the way a feature does; the starter's handler maps it. */
    @TestConfiguration
    static class Service {

        @Bean
        BindableService rateLimitedService() {
            return () -> ServerServiceDefinition.builder("test.Channels")
                    .addMethod(CALL, ServerCalls.asyncUnaryCall((request, reply) -> {
                        throw rateLimited();
                    }))
                    .build();
        }
    }

    /** The two contract schemas, with their $refs inlined (the validator then needs no files). */
    static final class Contracts {

        static final JsonSchema GRAPHQL_ERROR;
        static final JsonSchema WEBSOCKET_ERROR;

        static {
            JsonNode common = yaml("sparta/contracts/common.yaml");
            JsonNode bff = yaml("sparta/contracts/bff-api.yaml");
            JsonNode chat = yaml("sparta/contracts/chat-websocket.yaml");
            GRAPHQL_ERROR = schema(inline(bff.at("/components/schemas/GraphQLError"), bff, common));
            WEBSOCKET_ERROR = schema(inline(chat.at("/components/messages/error/payload"), chat, common));
        }

        private Contracts() {
        }

        private static JsonNode yaml(String resource) {
            try (InputStream in = ErrorChannelsTest.class.getClassLoader().getResourceAsStream(resource)) {
                if (in == null) {
                    throw new IllegalStateException(resource + " is not on the test class path");
                }
                return new YAMLMapper().readTree(in);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /** Replaces each {$ref: '#/...'} with that part of {@code doc}, and './common.yaml#/...' with common's. */
        private static JsonNode inline(JsonNode node, JsonNode doc, JsonNode common) {
            if (node.isObject() && node.has("$ref")) {
                String ref = node.get("$ref").asText();
                int hash = ref.indexOf('#');
                JsonNode from = ref.startsWith("./common.yaml") ? common : doc;
                JsonNode target = from.at(ref.substring(hash + 1));
                if (target.isMissingNode()) {
                    throw new IllegalStateException("cannot resolve " + ref);
                }
                return inline(target, from, common);
            }
            if (node.isObject()) {
                ObjectNode copy = JSON2.createObjectNode();
                node.properties().forEach(f -> copy.set(f.getKey(), inline(f.getValue(), doc, common)));
                return copy;
            }
            if (node.isArray()) {
                var copy = JSON2.createArrayNode();
                node.forEach(item -> copy.add(inline(item, doc, common)));
                return copy;
            }
            return node;
        }

        private static JsonSchema schema(JsonNode node) {
            ObjectNode root = (ObjectNode) node.deepCopy();
            root.put("$schema", "https://json-schema.org/draft/2020-12/schema");
            return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(root);
        }
    }

    static final class Text implements MethodDescriptor.Marshaller<String> {
        @Override
        public InputStream stream(String value) {
            return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public String parse(InputStream stream) {
            try {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
