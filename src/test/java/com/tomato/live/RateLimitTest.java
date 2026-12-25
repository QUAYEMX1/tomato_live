package com.tomato.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Bonus: the token bucket really returns 429 once a caller exhausts its burst. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ratelimit-test;DB_CLOSE_DELAY=-1",
        "tomato.rate-limit.enabled=true",
        "tomato.rate-limit.default-per-second=2"
})
@AutoConfigureMockMvc
class RateLimitTest {

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper mapper;

    @Test
    void burstIsLimitedWith429AndTheStandardErrorBody() throws Exception {
        String token = mapper.readTree(mvc.perform(post("/api/eval/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"admin\",\"id\":\"adm_rate\"}"))
                .andReturn().getResponse().getContentAsString()).path("token").asText();

        int ok = 0;
        int limited = 0;
        String errorCode = null;
        for (int i = 0; i < 8; i++) {
            var response = mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + token))
                    .andReturn().getResponse();
            if (response.getStatus() == 200) {
                ok++;
            } else if (response.getStatus() == 429) {
                limited++;
                errorCode = mapper.readTree(response.getContentAsString()).at("/error/code").asText();
            }
        }

        assertThat(ok).isGreaterThan(0);
        assertThat(limited).isGreaterThan(0);
        assertThat(errorCode).isEqualTo("RATE_LIMITED");
    }
}
