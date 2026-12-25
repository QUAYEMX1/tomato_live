package com.tomato.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:api-test;DB_CLOSE_DELAY=-1",
        "tomato.rate-limit.enabled=false"
})
@AutoConfigureMockMvc
class OrderApiTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper mapper;

    String customerToken;
    String restaurantToken;
    String riderToken;
    String restaurantId;

    @BeforeEach
    void setUp() throws Exception {
        JsonNode actors = mapper.readTree(mvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"riders":1,"restaurants":1,"customers":1,
                                 "near":{"lat":12.9716,"lng":77.5946},"rider_capacity":2}
                                """))
                .andReturn().getResponse().getContentAsString());
        customerToken = actors.at("/customers/0/token").asText();
        restaurantToken = actors.at("/restaurants/0/token").asText();
        riderToken = actors.at("/riders/0/token").asText();
        restaurantId = actors.at("/restaurants/0/id").asText();
    }

    @Test
    void createIsIdempotentAndReturnsContractFields() throws Exception {
        String body = orderBody("19.00");
        MockHttpServletResponse first = postOrder("key-1", body);
        assertThat(first.getStatus()).isEqualTo(201);
        JsonNode created = mapper.readTree(first.getContentAsString());
        assertThat(created.path("status").asText()).isEqualTo("PLACED");
        assertThat(created.path("id").asText()).startsWith("ord_");
        assertThat(created.path("total").decimalValue()).isEqualByComparingTo("19.00");

        MockHttpServletResponse replay = postOrder("key-1", body);
        assertThat(replay.getStatus()).isEqualTo(200);
        assertThat(mapper.readTree(replay.getContentAsString()).path("id").asText())
                .isEqualTo(created.path("id").asText());

        MockHttpServletResponse conflicting = postOrder("key-1", orderBody("21.00"));
        assertThat(conflicting.getStatus()).isEqualTo(409);
        assertThat(mapper.readTree(conflicting.getContentAsString()).at("/error/code").asText())
                .isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void illegalTransitionIsRejectedWithAConsistentError() throws Exception {
        String orderId = createOrder("key-2");
        MockHttpServletResponse response = changeStatus(orderId, "DELIVERED", restaurantToken);
        assertThat(response.getStatus()).isEqualTo(409);
        JsonNode error = mapper.readTree(response.getContentAsString()).path("error");
        assertThat(error.path("code").asText()).isEqualTo("ILLEGAL_TRANSITION");
        assertThat(error.path("details").path("from").asText()).isEqualTo("PLACED");
    }

    @Test
    void roleChecksAreEnforced() throws Exception {
        String orderId = createOrder("key-3");
        // a customer cannot accept their own order: only the restaurant can
        MockHttpServletResponse response = changeStatus(orderId, "ACCEPTED", customerToken);
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(mapper.readTree(response.getContentAsString()).at("/error/code").asText())
                .isEqualTo("FORBIDDEN");
    }

    @Test
    void unknownStatusIsAValidationError() throws Exception {
        String orderId = createOrder("key-4");
        MockHttpServletResponse response = changeStatus(orderId, "FLYING", restaurantToken);
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(mapper.readTree(response.getContentAsString()).at("/error/code").asText())
                .isEqualTo("INVALID_STATUS");
    }

    @Test
    void landingPageIsPublic() throws Exception {
        MockHttpServletResponse response = mvc.perform(get("/")).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(mapper.readTree(response.getContentAsString()).path("service").asText())
                .isEqualTo("Tomato Live");
    }

    @Test
    void authenticationIsRequired() throws Exception {
        MockHttpServletResponse response = mvc.perform(get("/api/orders/ord_missing")).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(mapper.readTree(response.getContentAsString()).at("/error/code").asText())
                .isEqualTo("UNAUTHENTICATED");
    }

    @Test
    void wrongMethodUsesTheSameErrorEnvelope() throws Exception {
        MockHttpServletResponse response = mvc.perform(post("/api/auth/me")
                        .header("Authorization", "Bearer " + customerToken))
                .andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(405);
        assertThat(mapper.readTree(response.getContentAsString()).at("/error/code").asText())
                .isEqualTo("METHOD_NOT_ALLOWED");
    }

    @Test
    void supportAnswersFromRealDataAndNeverInventsAStatus() throws Exception {
        String orderId = createOrder("key-5");
        MockHttpServletResponse known = mvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_id\":\"" + orderId + "\",\"question\":\"where is my order?\"}"))
                .andReturn().getResponse();
        assertThat(known.getStatus()).isEqualTo(200);
        JsonNode body = mapper.readTree(known.getContentAsString());
        assertThat(body.path("grounded").asBoolean()).isTrue();
        assertThat(body.path("status").asText()).isEqualTo("PLACED");

        MockHttpServletResponse unknown = mvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_id\":\"ord_doesnotexist\",\"question\":\"where is my order?\"}"))
                .andReturn().getResponse();
        JsonNode unknownBody = mapper.readTree(unknown.getContentAsString());
        assertThat(unknownBody.path("grounded").asBoolean()).isFalse();
        assertThat(unknownBody.has("status")).isFalse();
    }

    @Test
    void riderCanOnlyPingAsThemselves() throws Exception {
        MockHttpServletResponse forbidden = mvc.perform(post("/api/riders/rdr_someone_else/location")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":12.97,\"lng\":77.59}"))
                .andReturn().getResponse();
        assertThat(forbidden.getStatus()).isEqualTo(403);
    }

    private String orderBody(String total) {
        return """
                {"restaurant_id":"%s","items":[{"name":"Pizza","price":%s,"qty":1}]}
                """.formatted(restaurantId, total);
    }

    private MockHttpServletResponse postOrder(String key, String body) throws Exception {
        return mvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn().getResponse();
    }

    private String createOrder(String key) throws Exception {
        MockHttpServletResponse response = postOrder(key, orderBody("10.00"));
        assertThat(response.getStatus()).isEqualTo(201);
        return mapper.readTree(response.getContentAsString()).path("id").asText();
    }

    private MockHttpServletResponse changeStatus(String orderId, String status, String token) throws Exception {
        return mvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("status", status))))
                .andReturn().getResponse();
    }
}
