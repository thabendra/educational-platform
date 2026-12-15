package com.sparta.platform.core.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import io.grpc.Status;

/** Contract test (PLT-03): the generated enum is exactly contracts/errors/error-catalogue.yaml. */
class ErrorCodeTest {

    private static Map<String, Map<String, Object>> catalogue;

    @BeforeAll
    @SuppressWarnings("unchecked")
    static void readCatalogue() throws IOException {
        String text = Files.readString(Path.of(System.getProperty("sparta.error-catalogue")));
        Map<String, Object> root = new Yaml(new SafeConstructor(new LoaderOptions())).load(text);
        catalogue = (Map<String, Map<String, Object>>) root.get("codes");
    }

    @Test
    void theEnumHasExactlyTheCataloguesCodes() {
        assertThat(Arrays.stream(ErrorCode.values()).map(Enum::name))
                .containsExactlyElementsOf(catalogue.keySet());
    }

    @Test
    void everyCodeCarriesItsCatalogueValues() {
        for (ErrorCode code : ErrorCode.values()) {
            Map<String, Object> entry = catalogue.get(code.name());
            assertThat(code.httpStatus()).as(code + " http").isEqualTo(entry.get("http"));
            assertThat(code.grpcCode().name()).as(code + " grpc").isEqualTo(entry.get("grpc"));
            assertThat(code.message()).as(code + " message").isEqualTo(entry.get("message"));
            assertThat(code.retry().name()).as(code + " retry").isEqualTo(entry.get("retry"));
        }
    }

    @Test
    void theCodesThisSpecNamesAreThere() {
        assertThat(ErrorCode.EDIT_CONFLICT.httpStatus()).isEqualTo(409);
        assertThat(ErrorCode.EDIT_CONFLICT.grpcCode()).isEqualTo(Status.Code.ABORTED);
        assertThat(ErrorCode.EDIT_CONFLICT.retry()).isEqualTo(Retry.NO);
        assertThat(ErrorCode.RESEND_TOO_SOON.message()).isEqualTo("You can request a new code in {retryAfterSec} seconds.");
        assertThat(ErrorCode.INTERNAL_ERROR.httpStatus()).isEqualTo(500);
        assertThat(ErrorCode.SERVICE_UNAVAILABLE.grpcCode()).isEqualTo(Status.Code.UNAVAILABLE);
    }
}
