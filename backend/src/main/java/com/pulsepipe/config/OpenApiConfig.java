package com.pulsepipe.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {
    @Bean
    public OpenAPI pulsePipeOpenApi() {
        return new OpenAPI()
                .info(new Info().title("PulsePipe API").version("v1")
                        .description("""
                                Event ingestion, asynchronous processing and self-healing recovery.

                                **Authentication**
                                * Dashboard users: `POST /api/v1/auth/login` returns a JWT; send it as `Authorization: Bearer <token>`.
                                * External producers: send an API key in the `X-API-Key` header (ingestion and read-only event access).

                                All downstream destinations in this build are **simulated demonstration integrations**.
                                """))
                .components(new Components()
                        .addSecuritySchemes("bearerAuth", new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT"))
                        .addSecuritySchemes("apiKey", new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY).in(SecurityScheme.In.HEADER).name("X-API-Key")))
                .addSecurityItem(new SecurityRequirement().addList("bearerAuth"))
                .addSecurityItem(new SecurityRequirement().addList("apiKey"));
    }
}
