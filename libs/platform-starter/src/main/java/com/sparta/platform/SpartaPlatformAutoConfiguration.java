package com.sparta.platform;

import com.sparta.platform.config.SpartaServiceProperties;
import com.sparta.platform.core.error.GrpcErrorMapper;
import com.sparta.platform.error.ErrorReplies;
import com.sparta.platform.error.SpartaDataExceptionHandler;
import com.sparta.platform.error.SpartaErrorController;
import com.sparta.platform.error.SpartaExceptionHandler;
import com.sparta.platform.grpc.GrpcHealthBridge;
import com.sparta.platform.grpc.GrpcRequestIdInterceptor;
import com.sparta.platform.grpc.SpartaGrpcExceptionHandler;
import com.sparta.platform.json.SpartaJsonConfiguration;
import com.sparta.platform.lifecycle.LifecycleEvents;
import com.sparta.platform.web.InFlightRequests;
import com.sparta.platform.web.MaxRequestSizeFilter;
import com.sparta.platform.web.RequestIdFilter;

import io.grpc.protobuf.services.HealthStatusManager;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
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
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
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
        ErrorReplies spartaErrorReplies(@Qualifier(SpartaJsonConfiguration.LENIENT) JsonMapper mapper) {
            return new ErrorReplies(mapper);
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
        SpartaExceptionHandler spartaExceptionHandler() {
            return new SpartaExceptionHandler();
        }

        @Bean
        SpartaErrorController spartaErrorController(ErrorReplies errors) {
            return new SpartaErrorController(errors);
        }

        /** Edit conflicts and unhandled constraints, in services that use JPA (PLT-03). */
        @Configuration(proxyBeanMethods = false)
        @ConditionalOnClass(name = {"org.springframework.orm.ObjectOptimisticLockingFailureException",
                "jakarta.persistence.OptimisticLockException"})
        static class Data {

            @Bean
            SpartaDataExceptionHandler spartaDataExceptionHandler() {
                return new SpartaDataExceptionHandler();
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(HealthStatusManager.class)
    static class Grpc {

        /** Outermost, so everything inside it (also the error handler's logs) has the request id. */
        @Bean
        @GlobalServerInterceptor
        @Order(Ordered.HIGHEST_PRECEDENCE)
        GrpcRequestIdInterceptor spartaGrpcRequestIdInterceptor() {
            return new GrpcRequestIdInterceptor();
        }

        /** Every gRPC error leaves through GrpcErrorMapper, so callers get the catalogue code (PLT-03). */
        @Bean
        SpartaGrpcExceptionHandler spartaGrpcExceptionHandler() {
            return new SpartaGrpcExceptionHandler();
        }

        /**
         * The first error a process sends takes over a second cold (CON-02): done once when every bean is made,
         * before the gRPC server starts and the service is ready, so no caller's first error times out.
         */
        @Bean
        SmartInitializingSingleton spartaGrpcErrorWarmUp() {
            return GrpcErrorMapper::warmUp;
        }

        @Bean
        @ConditionalOnBean(HealthStatusManager.class)
        GrpcHealthBridge spartaGrpcHealthBridge(HealthStatusManager health) {
            return new GrpcHealthBridge(health);
        }
    }
}
