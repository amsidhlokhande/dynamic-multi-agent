package com.amsidh.mvc.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class OpenApiConfiguration {

    @Bean
    OpenAPI dynamicTripPlannerOpenApi() {
        return new OpenAPI()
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
