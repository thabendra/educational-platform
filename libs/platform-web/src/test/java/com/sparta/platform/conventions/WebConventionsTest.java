package com.sparta.platform.conventions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

import com.sparta.platform.json.SpartaJsonConfiguration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.databind.json.JsonMapper;

/** platform-web in a running service: request bodies follow the text rules, nothing else does (CON-04). */
@SpringBootTest(classes = WebConventionsTest.App.class, properties = {"spring.grpc.server.port=0",
        // No database here: JDBC is on the test classpath only for the idempotency store tests.
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration"})
@AutoConfigureMockMvc
class WebConventionsTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    @Qualifier(SpartaJsonConfiguration.LENIENT)
    JsonMapper lenient;

    @Test
    void aRequestBodyIsCleanedBeforeValidation() throws Exception {
        mvc.perform(post("/t/people").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"  Ann  \", \"bio\": \"one\\r\\ntwo\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Ann"))
                .andExpect(jsonPath("$.bio").value("one\ntwo"));
    }

    @Test
    void aControlCharacterIs400FieldInvalidNamingTheField() throws Exception {   // AC-6
        mvc.perform(post("/t/people").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"  Ann\\u0007  \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("FIELD_INVALID"))
                .andExpect(jsonPath("$.error.field").value("name"));
    }

    @Test
    void blankIsMissingSoNotNullFails() throws Exception {
        mvc.perform(post("/t/people").contentType(MediaType.APPLICATION_JSON).content("{\"name\": \"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("FIELD_INVALID"))
                .andExpect(jsonPath("$.error.field").value("name"));
    }

    @Test
    void tooLongInCharactersIsFieldInvalid() throws Exception {
        mvc.perform(post("/t/people").contentType(MediaType.APPLICATION_JSON).content("{\"name\": \"Annabelle\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.field").value("name"));
        mvc.perform(post("/t/people").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"😀😀😀😀😀\"}"))
                .andExpect(status().isOk());   // 5 emoji: 5 characters, though 10 UTF-16 units
    }

    @Test
    void theLenientMapperOfEventsAndRedisIsNotChanged() {
        assertThat(lenient.readValue("{\"name\": \"  Ann\\u0007  \"}", Person.class).name()).isEqualTo("  Ann\u0007  ");
    }

    @Test
    void theJsonOnlyCheckIsWiredIn() throws Exception {
        mvc.perform(post("/t/people").contentType(MediaType.TEXT_PLAIN).content("{\"name\": \"Ann\"}"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.error.code").value("UNSUPPORTED_MEDIA_TYPE"));
    }

    record Person(@NotNull @TextLength(max = 5) String name, @MultiLine String bio) {
    }

    @SpringBootApplication
    static class App {

        @RestController
        static class People {

            @PostMapping("/t/people")
            Person echo(@Valid @RequestBody Person person) {
                return person;
            }
        }
    }
}
