package com.sparta.platform;

import com.sparta.platform.config.SpartaServiceProperties;
import com.sparta.platform.error.ErrorCatalogue;
import com.sparta.platform.error.ErrorReplies;
import com.sparta.platform.error.PlatformErrorCodes;
import com.sparta.platform.error.SpartaErrorController;
import com.sparta.platform.error.SpartaExceptionHandler;
import com.sparta.platform.grpc.GrpcHealthBridge;
import com.sparta.platform.grpc.GrpcRequestIdInterceptor;
import com.sparta.platform.json.SpartaJsonConfiguration;
import com.sparta.platform.lifecycle.LifecycleEvents;
import com.sparta.platform.web.InFlightRequests;
import com.sparta.platform.web.MaxRequestSizeFilter;
import com.sparta.platform.web.RequestIdFilter;

import io.grpc.protobuf.services.HealthStatusManager;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.info.BuildProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.grpc.server.GlobalServerInterceptor;

import tools.jackson.databind.json.JsonMapper;

/**
 * Everything a SPARTA service gets from libs/platform-starter (PLT-01). The Spring MVC parts switch on
 * only in servlet applications, so the reactive gateway can use the rest.
 */
@AutoConfiguration(before = ErrorMvcAutoConfiguration.class, after = SpartaJsonConfiguration.class)
@EnableConfigurationProperties(SpartaServiceProperties.class)
public class SpartaPlatformAutoConfiguration {

    @Bean
    ErrorCatalogue spartaErrorCatalogue() {
        ErrorCatalogue catalogue = ErrorCatalogue.load();
        PlatformErrorCodes.ALL.forEach(catalogue::get); // fails start-up if a code is missing
        return catalogue;
    }

    @Bean
    LifecycleEvents spartaLifecycleEvents(Environment environment, ObjectProvider<BuildProperties> build,
            ObjectProvider<InFlightRequests> inFlight) {
        return new LifecycleEvents(environment, build, inFlight);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    static class Web {

        @Bean
        InFlightRequests spartaInFlightRequests() {
            return new InFlightRequests();
        }

        @Bean
        ErrorReplies spartaErrorReplies(ErrorCatalogue catalogue,
                @Qualifier(SpartaJsonConfiguration.LENIENT) JsonMapper mapper) {
            return new ErrorReplies(catalogue, mapper);
        }

        @Bean
        FilterRegistrationBean<RequestIdFilter> spartaRequestIdFilter(InFlightRequests inFlight) {
            var registration = new FilterRegistrationBean<>(new RequestIdFilter(inFlight));
            registration.setOrder(RequestIdFilter.ORDER);
            return registration;
        }

        @Bean
        FilterRegistrationBean<MaxRequestSizeFilter> spartaMaxRequestSizeFilter(SpartaServiceProperties settings,
                ErrorReplies errors) {
            var filter = new MaxRequestSizeFilter(settings.maxRequestBytes(), errors);
            var registration = new FilterRegistrationBean<>(filter);
            registration.setOrder(filter.getOrder());
            return registration;
        }

        @Bean
        SpartaExceptionHandler spartaExceptionHandler(ErrorCatalogue catalogue) {
            return new SpartaExceptionHandler(catalogue);
        }

        @Bean
        SpartaErrorController spartaErrorController(ErrorReplies errors) {
            return new SpartaErrorController(errors);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(HealthStatusManager.class)
    static class Grpc {

        @Bean
        @GlobalServerInterceptor
        GrpcRequestIdInterceptor spartaGrpcRequestIdInterceptor() {
            return new GrpcRequestIdInterceptor();
        }

        @Bean
        @ConditionalOnBean(HealthStatusManager.class)
        GrpcHealthBridge spartaGrpcHealthBridge(HealthStatusManager health) {
            return new GrpcHealthBridge(health);
        }
    }
}
