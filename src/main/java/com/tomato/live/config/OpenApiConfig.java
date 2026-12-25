package com.tomato.live.config;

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
    public OpenAPI tomatoOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("Tomato Live API")
                        .version("1.0.0")
                        .description("""
                                Order dispatch and live tracking backend.

                                **Auth**: send `Authorization: Bearer <jwt>`. Get tokens for test actors with
                                `POST /api/eval/actors`. The SSE tracking endpoint also accepts `?token=<jwt>`
                                because browser EventSource cannot set headers.

                                **Realtime**: `GET /api/orders/{id}/track` returns Server-Sent Events with
                                `snapshot`, `status`, `rider_location` and `eta` events.
                                """))
                .components(new Components().addSecuritySchemes("bearer",
                        new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT")))
                .addSecurityItem(new SecurityRequirement().addList("bearer"));
    }
}
