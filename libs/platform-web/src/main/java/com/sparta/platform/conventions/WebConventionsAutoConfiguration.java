package com.sparta.platform.conventions;

import com.sparta.platform.SpartaPlatformAutoConfiguration;
import com.sparta.platform.error.ErrorReplies;
import com.sparta.platform.json.SpartaJsonConfiguration.RestRequestCustomizer;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;

/** The API conventions of CON-04 in every servlet service that has platform-web. */
@AutoConfiguration(after = SpartaPlatformAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class WebConventionsAutoConfiguration {

    @Bean
    FilterRegistrationBean<JsonOnlyFilter> spartaJsonOnlyFilter(ErrorReplies errors) {
        var registration = new FilterRegistrationBean<>(new JsonOnlyFilter(errors));
        registration.setOrder(JsonOnlyFilter.ORDER);
        return registration;
    }

    /** The text rules for every String of a REST request body (TextNormalizer, @MultiLine). */
    @Bean
    RestRequestCustomizer spartaTextNormalizer() {
        return builder -> builder.addModule(TextNormalizer.module());
    }
}
