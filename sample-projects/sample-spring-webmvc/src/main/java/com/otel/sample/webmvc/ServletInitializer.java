package com.otel.sample.webmvc;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.support.SpringBootServletInitializer;

/**
 * Enables deployment of the sample as a WAR on WildFly / JBoss EAP 8 (Jakarta EE 10).
 */
public class ServletInitializer extends SpringBootServletInitializer {

    @Override
    protected SpringApplicationBuilder configure(SpringApplicationBuilder application) {
        return application.sources(SampleWebMvcApplication.class);
    }
}
