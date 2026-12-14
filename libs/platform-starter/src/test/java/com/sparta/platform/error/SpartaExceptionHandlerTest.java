package com.sparta.platform.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sparta.platform.TestApplication;
import com.sparta.platform.testing.ErrorSchema;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

/** Each framework error maps to the right catalogue code, always in the Error schema (PLT-01). */
@SpringBootTest(classes = TestApplication.class, properties = {
        "sparta.service.max-request-bytes=200",
        "spring.grpc.server.port=0",
})
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class SpartaExceptionHandlerTest {

    private static final String ID = "0190f5c2-1d2e-7a3b-8c4d-5e6f7a8b9c0d";

    @Autowired
    MockMvc mvc;

    @Test
    void okReplyCarriesRequestIdAndNoStore() throws Exception {
        mvc.perform(get("/t/ok").header("X-Request-Id", ID))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", ID))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.at").value("2026-01-02T03:04:05Z"));
    }

    @Test
    void unknownPathIs404() throws Exception {
        expectError(mvc.perform(get("/no-such-path").header("X-Request-Id", ID)), 404, "NOT_FOUND")
                .andExpect(jsonPath("$.error.requestId").value(ID))
                .andExpect(jsonPath("$.error.message").value("This item doesn't exist or is no longer available."))
                .andExpect(header().string("X-Request-Id", ID));
    }

    @Test
    void wrongMethodIs405WithAllow() throws Exception {
        expectError(mvc.perform(delete("/t/ok")), 405, "METHOD_NOT_ALLOWED")
                .andExpect(header().string("Allow", "GET"));
    }

    @Test
    void badJsonIs400WithoutField() throws Exception {
        expectError(postJson("{not json"), 400, "FIELD_INVALID")
                .andExpect(jsonPath("$.error.field").doesNotExist());
    }

    @Test
    void fieldNamedAsNullWhenUnknown() throws Exception {
        String body = postJson("{not json").andReturn().getResponse().getContentAsString();
        assertThat(body).contains("\"field\":null");
    }

    @Test
    void wrongTypeNamesTheField() throws Exception {
        expectError(postJson("{\"name\":\"a\",\"count\":\"many\"}"), 400, "FIELD_INVALID")
                .andExpect(jsonPath("$.error.field").value("count"));
    }

    @Test
    void unknownFieldIsRefusedAndNamed() throws Exception {
        expectError(postJson("{\"name\":\"a\",\"extra\":1}"), 400, "FIELD_INVALID")
                .andExpect(jsonPath("$.error.field").value("extra"));
    }

    @Test
    void nestedUnknownFieldNamesTheJsonPath() throws Exception {
        expectError(postJson("{\"name\":\"a\",\"items\":[{\"name\":\"x\",\"bad\":1}]}"), 400, "FIELD_INVALID")
                .andExpect(jsonPath("$.error.field").value("items[0].bad"));
    }

    @Test
    void validationFailureNamesTheField() throws Exception {
        expectError(postJson("{\"name\":\"\"}"), 400, "FIELD_INVALID")
                .andExpect(jsonPath("$.error.field").value("name"))
                .andExpect(jsonPath("$.error.message").value("Check this field."));
    }

    @Test
    void wrongParameterTypeNamesTheParameter() throws Exception {
        expectError(mvc.perform(get("/t/param").param("size", "big")), 400, "FIELD_INVALID")
                .andExpect(jsonPath("$.error.field").value("size"));
    }

    @Test
    void missingParameterNamesTheParameter() throws Exception {
        expectError(mvc.perform(get("/t/param")), 400, "FIELD_INVALID")
                .andExpect(jsonPath("$.error.field").value("size"));
    }

    @Test
    void tooLargeBodyIs413() throws Exception {
        expectError(postJson("{\"name\":\"" + "a".repeat(300) + "\"}"), 413, "PAYLOAD_TOO_LARGE");
    }

    @Test
    void notJsonIs415() throws Exception {
        expectError(mvc.perform(post("/t/body").contentType(MediaType.TEXT_PLAIN).content("hi")),
                415, "UNSUPPORTED_MEDIA_TYPE");
    }

    @Test
    void bugIs500WithCatalogueTextOnlyAndAnErrorLog(CapturedOutput output) throws Exception {
        String body = expectError(mvc.perform(get("/t/boom").header("X-Request-Id", ID)), 500, "INTERNAL_ERROR")
                .andExpect(jsonPath("$.error.message")
                        .value("Something went wrong. Try again; if it keeps happening, quote this code."))
                .andReturn().getResponse().getContentAsString();

        assertThat(body).doesNotContain("secret internal detail").doesNotContain("IllegalStateException")
                .doesNotContain("at com.sparta");
        assertThat(output.getOut()).contains("\"level\":\"ERROR\"").contains("\"requestId\":\"" + ID + "\"")
                .contains("\"event\":\"request.failed\"").contains("\"path\":\"/t/boom\"")
                .contains("java.lang.IllegalStateException: secret internal detail");
    }

    @Test
    void downDatabaseIs503() throws Exception {
        expectError(mvc.perform(get("/t/db-down")), 503, "SERVICE_UNAVAILABLE");
    }

    @Test
    void statusCodesMapToCatalogueCodes() {
        assertThat(SpartaExceptionHandler.codeFor(HttpStatusCode.valueOf(400))).isEqualTo("FIELD_INVALID");
        assertThat(SpartaExceptionHandler.codeFor(HttpStatusCode.valueOf(422))).isEqualTo("FIELD_INVALID");
        assertThat(SpartaExceptionHandler.codeFor(HttpStatusCode.valueOf(404))).isEqualTo("NOT_FOUND");
        assertThat(SpartaExceptionHandler.codeFor(HttpStatusCode.valueOf(405))).isEqualTo("METHOD_NOT_ALLOWED");
        assertThat(SpartaExceptionHandler.codeFor(HttpStatusCode.valueOf(406))).isEqualTo("UNSUPPORTED_MEDIA_TYPE");
        assertThat(SpartaExceptionHandler.codeFor(HttpStatusCode.valueOf(413))).isEqualTo("PAYLOAD_TOO_LARGE");
        assertThat(SpartaExceptionHandler.codeFor(HttpStatusCode.valueOf(415))).isEqualTo("UNSUPPORTED_MEDIA_TYPE");
        assertThat(SpartaExceptionHandler.codeFor(HttpStatusCode.valueOf(500))).isEqualTo("INTERNAL_ERROR");
        assertThat(SpartaExceptionHandler.codeFor(HttpStatusCode.valueOf(503))).isEqualTo("SERVICE_UNAVAILABLE");
    }

    private ResultActions postJson(String json) throws Exception {
        return mvc.perform(post("/t/body").contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions expectError(ResultActions actions, int status, String code) throws Exception {
        MvcResult result = actions
                .andExpect(status().is(status))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().exists("X-Request-Id"))
                .andExpect(jsonPath("$.error.code").value(code))
                .andReturn();
        ErrorSchema.assertValid(result.getResponse().getContentAsString());
        assertThat(result.getResponse().getHeader("X-Request-Id"))
                .isEqualTo(com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(),
                        "$.error.requestId"));
        return actions;
    }
}
