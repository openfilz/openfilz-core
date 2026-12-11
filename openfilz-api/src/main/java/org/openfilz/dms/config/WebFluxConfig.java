
package org.openfilz.dms.config;

import tools.jackson.databind.json.JsonMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.openfilz.dms.converter.CustomJacksonPartArgumentResolver;
import org.springframework.boot.webflux.autoconfigure.ReactiveMultipartProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.codec.json.JacksonJsonDecoder;
import org.springframework.http.codec.json.JacksonJsonEncoder;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.web.reactive.config.WebFluxConfigurer;
import org.springframework.web.reactive.result.method.annotation.ArgumentResolverConfigurer;

/**
 * Configuration WebFlux et codecs JSON.
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
@EnableWebFlux
public class WebFluxConfig implements WebFluxConfigurer {

    private final JsonMapper objectMapper;
    private final CustomJacksonPartArgumentResolver customJacksonPartArgumentResolver;
    private final ReactiveMultipartProperties multipartProperties;

    @Override
    public void configureHttpMessageCodecs(ServerCodecConfigurer configurer) {

        configurer.defaultCodecs().jacksonJsonEncoder(new JacksonJsonEncoder(objectMapper));
        configurer.defaultCodecs().jacksonJsonDecoder(new JacksonJsonDecoder(objectMapper));
        // Registered before the default ResourceHttpMessageWriter: Range on a stored-object stream → full 200, not 416
        configurer.customCodecs().register(new OneShotStreamResourceWriter());
        // @EnableWebFlux keeps Boot's multipart customizer out: apply spring.webflux.multipart.* here
        MultipartReaderLimits.apply(configurer, multipartProperties);

        log.info("WebFlux codecs configured with custom ObjectMapper");
    }

    /** Re-cuts multipart request bodies for the Framework 7.1.0 multipart reader, see {@link MultipartBoundaryChunking}. */
    @Bean
    public static MultipartBoundaryChunking multipartBoundaryChunking() {
        return new MultipartBoundaryChunking();
    }

    @Override
    public void configureArgumentResolvers(ArgumentResolverConfigurer configurer) {
        configurer.addCustomResolver(customJacksonPartArgumentResolver);
    }
}
