package com.example.quickstart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.khopland.kvittering.test.TestDatabase;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = "spring.docker.compose.enabled=false")
@AutoConfigureMockMvc
class QuickstartApplicationTest {

    private static final TestDatabase DB = TestDatabase.create();

    @AfterAll
    static void closeDb() {
        DB.close();
    }

    @TestConfiguration
    static class EmbeddedDbConfig {
        @Bean
        @Primary
        DataSource dataSource() {
            return DB.dataSource();
        }
    }

    @Autowired
    MockMvc mockMvc;

    @Test
    void retriesReplayExactOrderWithoutDuplicatingRow() throws Exception {
        String payload = "{\"item\":\"Coffee\",\"amountOre\":4900}";

        MvcResult first = mockMvc.perform(post("/api/orders")
                        .header("Idempotency-Key", "demo-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated())
                .andExpect(header().exists("Location"))
                .andExpect(header().doesNotExist("Idempotency-Replayed"))
                .andReturn();

        MvcResult second = mockMvc.perform(post("/api/orders")
                        .header("Idempotency-Key", "demo-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotency-Replayed", "true"))
                .andReturn();

        assertThat(second.getResponse().getContentAsString())
                .isEqualTo(first.getResponse().getContentAsString());

        // Different payload with the same key is rejected with 422
        mockMvc.perform(post("/api/orders")
                        .header("Idempotency-Key", "demo-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"item\":\"Tea\",\"amountOre\":3500}"))
                .andExpect(status().isUnprocessableContent());

        // Only 1 order row exists in Postgres
        mockMvc.perform(get("/api/orders"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));
    }
}
