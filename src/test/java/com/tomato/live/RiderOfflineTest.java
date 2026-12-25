package com.tomato.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.repo.RiderRepository;
import com.tomato.live.service.EvalService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M3: a rider that stops sending location pings goes offline after the configured silence
 * window. The window is shortened to 1 second so the test does not wait a full minute.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:offline-test;DB_CLOSE_DELAY=-1",
        "tomato.dispatch.offline-after-seconds=1",
        "tomato.rate-limit.enabled=false"
})
@SuppressWarnings("unchecked")
class RiderOfflineTest {

    @Autowired
    EvalService evalService;
    @Autowired
    RiderRepository riderRepository;
    @Autowired
    ObjectMapper mapper;

    @Test
    void silentRiderIsMarkedOffline() throws Exception {
        Map<String, Object> actors = evalService.createActors(mapper.readTree("""
                {"riders":1,"restaurants":1,"customers":1,"near":{"lat":14.1000,"lng":75.1000}}
                """));
        String riderId = (String) ((Map<String, Object>) ((List<?>) actors.get("riders")).get(0)).get("id");

        assertThat(riderRepository.findById(riderId).orElseThrow().isOnline()).isTrue();
        Thread.sleep(8000); // longer than the 1 s silence window + the 5 s sweep interval
        assertThat(riderRepository.findById(riderId).orElseThrow().isOnline()).isFalse();
    }
}
