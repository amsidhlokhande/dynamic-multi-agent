package com.amsidh.mvc.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class OpenApiConfiguration {

    private static final String API_KEY_SCHEME = "ApiKeyAuth";

    @Bean
    OpenAPI dynamicTripPlannerOpenApi() {
        return new OpenAPI()
                .components(new Components().addSecuritySchemes(
                        API_KEY_SCHEME,
                        new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER)
                                .name(ApiSecurityFilter.API_KEY_HEADER)
                                .description(
                                        "API key required in the "
                                                + ApiSecurityFilter.API_KEY_HEADER
                                                + " header (enabled by default; do not pass in query parameters or cookies)."
                                )
                ))
                .addSecurityItem(new SecurityRequirement().addList(API_KEY_SCHEME))
                .info(new Info()
                        .title("Dynamic Trip Planner API")
                        .version("0.0.1-SNAPSHOT")
                        .description(
                                "Supervisor-orchestrated multi-agent trip planning service (INR only) "
                                        + "powered by Spring AI with deterministic Java validation and BigDecimal budgeting. "
                                        + "All prices and availability are unverified estimates."
                        ));
    }
}
