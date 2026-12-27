package com.gdamiens.website.configuration;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.filter.ShallowEtagHeaderFilter;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;


@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final ApplicationProperties applicationProperties;

    public WebConfig(ApplicationProperties applicationProperties) {
        this.applicationProperties = applicationProperties;
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry
                .addMapping("/**")
                .allowedOriginPatterns(applicationProperties.getCorsAllowedOrigins().toArray(String[]::new))
                .allowedMethods("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                // Tokens travel in the Authorization header: no cookie, no credentials to allow
                .maxAge(3600);
    }

    /**
     * The map of the whole network, large and the same for days: an {@code ETag} made from the answer itself, which so
     * changes with the GTFS, IDFM's rail traces or a release that writes it otherwise, and a 304 without body to the
     * device that has it already. Weak: Tomcat doesn't compress an answer with a strong one.
     */
    @Bean
    public FilterRegistrationBean<ShallowEtagHeaderFilter> networkMapEtag() {
        ShallowEtagHeaderFilter filter = new ShallowEtagHeaderFilter();
        filter.setWriteWeakETag(true);
        FilterRegistrationBean<ShallowEtagHeaderFilter> registration = new FilterRegistrationBean<>(filter);
        registration.addUrlPatterns("/api/v2/line-paths", "/api/v2/stations");
        return registration;
    }
}
