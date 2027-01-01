package io.github.khopland.kvittering.spring;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.khopland.kvittering.IdempotencyMode;
import io.github.khopland.kvittering.Kvittering;
import io.github.khopland.kvittering.test.TestDatabase;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * End-to-end regression suite running on real embedded Tomcat to prove replay fidelity, non-interference
 * with unrelated endpoints, rollback on RELEASE responses, CORS/filter header handling, and HTTP edges.
 */
@SpringBootTest(
        classes = {
            KvitteringRealTomcatTest.TomcatTestApp.class,
            KvitteringRealTomcatTest.TestController.class,
            KvitteringRealTomcatTest.FailingTxService.class
        },
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "kvittering.sweep-interval=0s",
            "kvittering.max-request-body-bytes=512",
            "kvittering.max-response-body-bytes=256",
            "spring.flyway.enabled=false",
            "spring.liquibase.enabled=false"
        })
class KvitteringRealTomcatTest {

    private static final TestDatabase DB = TestDatabase.create();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @AfterAll
    static void tearDownDb() {
        DB.close();
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TestController controller;

    @Autowired
    TomcatTestApp.AuthGateInterceptor authGate;

    @Autowired
    Kvittering kvittering;

    @BeforeEach
    void reset() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS items (id TEXT PRIMARY KEY)");
        jdbc.execute("TRUNCATE TABLE items");
        jdbc.execute("TRUNCATE TABLE kvittering.record");
        controller.reset();
        authGate.rejectNext.set(false);
    }

    @Test
    void unrelatedAsyncStreamingAndLargeBodyPostsAreUntouched() throws Exception {
        // C5 regression: non-idempotent CompletableFuture POST returns full body
        HttpResponse<String> asyncResp = post("/plain/async", "{\"x\":1}", null, "application/json");
        assertThat(asyncResp.statusCode()).isEqualTo(200);
        assertThat(asyncResp.body()).isEqualTo("async-ok");

        // C5 regression: non-idempotent StreamingResponseBody POST returns full body
        HttpResponse<String> streamResp = post("/plain/stream", "{\"x\":1}", null, "application/json");
        assertThat(streamResp.statusCode()).isEqualTo(200);
        assertThat(streamResp.body()).isEqualTo("streamed-chunks");

        // C5 regression: non-idempotent POST larger than kvittering.max-request-body-bytes succeeds (no 413!)
        String bigBody = "a".repeat(2048);
        HttpResponse<String> bigResp = post("/plain/large", bigBody, null, "text/plain");
        assertThat(bigResp.statusCode()).isEqualTo(200);
        assertThat(bigResp.body()).isEqualTo("len=2048");
    }

    @Test
    void replayMatchesOriginalExactlyForVoidJsonStringAndProblemDetail() throws Exception {
        // C7 regression: void writing directly to HttpServletResponse
        HttpResponse<String> v1 = post("/idem/void-body", "{}", "k-void", "application/json");
        HttpResponse<String> v2 = post("/idem/void-body", "{}", "k-void", "application/json");
        assertThat(v1.statusCode()).isEqualTo(202);
        assertThat(v1.body()).isEqualTo("direct-written");
        assertThat(v2.statusCode()).isEqualTo(v1.statusCode());
        assertThat(v2.body()).isEqualTo(v1.body());
        assertThat(v2.headers().firstValue("Idempotency-Replayed")).contains("true");
        assertThat(controller.calls()).isEqualTo(1);

        // C7 regression: String return with produces=application/json preserves Content-Type
        HttpResponse<String> s1 = post("/idem/json-string", "{}", "k-jstr", "application/json");
        HttpResponse<String> s2 = post("/idem/json-string", "{}", "k-jstr", "application/json");
        assertThat(s1.statusCode()).isEqualTo(200);
        assertThat(s1.headers().firstValue("Content-Type").orElse("")).contains("application/json");
        assertThat(s2.headers().firstValue("Content-Type").orElse("")).contains("application/json");
        assertThat(s2.body()).isEqualTo(s1.body());
        assertThat(s2.headers().firstValue("Idempotency-Replayed")).contains("true");

        // C7 regression: ProblemDetail returned with 409 status (RELEASE by default -> NOT stored as 200!)
        HttpResponse<String> p1 = post("/idem/problem", "{}", "k-prob", "application/json");
        assertThat(p1.statusCode()).isEqualTo(409);
        assertThat(p1.headers().firstValue("Content-Type").orElse("")).contains("application/problem+json");
        assertThat(kvittering.admin().inspect(
                io.github.khopland.kvittering.IdempotencyKey.of("anonymous:POST:/idem/problem", "k-prob"))).isEmpty();
    }

    @Test
    void releaseStatusRollsBackDomainWritesAndHandlesCaughtTransactionalServiceException() throws Exception {
        // C4 regression 1: handler inserts a row then returns 503 -> insert rolls back AND key is released
        HttpResponse<String> r1 = post("/idem/insert-then-503", "{}", "k-503", "application/json");
        assertThat(r1.statusCode()).isEqualTo(503);
        assertThat(itemCount()).isZero();

        HttpResponse<String> r2 = post("/idem/insert-then-503", "{}", "k-503", "application/json");
        assertThat(r2.statusCode()).isEqualTo(503);
        assertThat(itemCount()).isZero();
        assertThat(controller.calls()).isEqualTo(2);

        // C4 regression 2: controller catches @Transactional service exception and returns 422 -> clean 422 (no 500 UnexpectedRollbackException!)
        HttpResponse<String> caught = post("/idem/catch-service-fail", "{}", "k-catch", "application/json");
        assertThat(caught.statusCode()).isEqualTo(422);
        assertThat(itemCount()).isZero();
    }

    @Test
    void replayDoesNotDuplicateCorsOrFilterHeaders() throws Exception {
        // H4 regression: CORS header and filter-added X-Request-Id must NOT duplicate or replay
        HttpResponse<String> r1 = post("/idem/json-string", "{}", "k-cors", "application/json");
        HttpResponse<String> r2 = post("/idem/json-string", "{}", "k-cors", "application/json");

        assertThat(r1.headers().allValues("Access-Control-Allow-Origin")).containsExactly("https://app.example");
        assertThat(r2.headers().allValues("Access-Control-Allow-Origin")).containsExactly("https://app.example");
        // Filter generated a fresh request ID per HTTP call; replay must not leak r1's request ID
        assertThat(r2.headers().allValues("X-Request-Id")).hasSize(1);
        assertThat(r2.headers().firstValue("X-Request-Id")).isNotEqualTo(r1.headers().firstValue("X-Request-Id"));
        // Handler-added header IS replayed once
        assertThat(r2.headers().allValues("X-Handler-Tag")).containsExactly("from-handler");
    }

    @Test
    void authInterceptorRejectionIsNeverCachedAndFormMultipartAndDuplicateHeadersAreRejected() throws Exception {
        // H1 regression: auth interceptor runs BEFORE KvitteringHandlerInterceptor (LOWEST_PRECEDENCE)
        authGate.rejectNext.set(true);
        HttpResponse<String> rejected = post("/idem/json-string", "{}", "k-auth", "application/json");
        assertThat(rejected.statusCode()).isEqualTo(302);
        assertThat(controller.calls()).isZero();

        // Retry after auth succeeds runs the real handler (NOT replaying the 302!)
        HttpResponse<String> allowed = post("/idem/json-string", "{}", "k-auth", "application/json");
        assertThat(allowed.statusCode()).isEqualTo(200);
        assertThat(allowed.headers().firstValue("Idempotency-Replayed")).isEmpty();
        assertThat(controller.calls()).isEqualTo(1);

        // H3 regression: form and multipart return 415 Unsupported Media Type
        HttpResponse<String> form = post("/idem/json-string", "a=1&b=2", "k-form", "application/x-www-form-urlencoded");
        assertThat(form.statusCode()).isEqualTo(415);

        String validMultipart = "--b\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"a.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\n"
                + "AAA\r\n"
                + "--b--\r\n";
        HttpResponse<String> multi = post("/idem/json-string", validMultipart, "k-multi", "multipart/form-data; boundary=b");
        assertThat(multi.statusCode()).isEqualTo(415);

        // M7 regression: duplicate Idempotency-Key headers return 400
        HttpRequest dupReq = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/idem/json-string"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "k-dup-1")
                .header("Idempotency-Key", "k-dup-2")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        HttpResponse<String> dupResp = HTTP.send(dupReq, HttpResponse.BodyHandlers.ofString());
        assertThat(dupResp.statusCode()).isEqualTo(400);
    }

    @Test
    void nonTransactionalOversizedResponseDoesNotReleaseAndPreventDuplicateSideEffect() throws Exception {
        // H2 regression: response > max-response-body-bytes (256) must NOT release the key and re-run the side effect!
        HttpResponse<String> r1 = post("/idem/non-tx-big", "{}", "k-big-nontx", "application/json");
        assertThat(r1.statusCode()).isEqualTo(201);
        assertThat(r1.body().length()).isGreaterThan(256);
        assertThat(controller.calls()).isEqualTo(1);

        // Second call replays stored status (201) + empty body WITHOUT re-invoking the side effect!
        HttpResponse<String> r2 = post("/idem/non-tx-big", "{}", "k-big-nontx", "application/json");
        assertThat(r2.statusCode()).isEqualTo(201);
        assertThat(r2.headers().firstValue("Idempotency-Replayed")).contains("true");
        assertThat(r2.body()).isEmpty();
        assertThat(controller.calls()).isEqualTo(1);
    }

    private HttpResponse<String> post(String path, String body, String idempotencyKey, String contentType)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private int itemCount() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM items", Integer.class);
        return count != null ? count : 0;
    }

    @Configuration
    @EnableAutoConfiguration
    static class TomcatTestApp implements WebMvcConfigurer {

        private final AuthGateInterceptor authGate = new AuthGateInterceptor();

        @Bean
        @Primary
        DataSource dataSource() {
            return DB.dataSource();
        }

        @Bean
        AuthGateInterceptor authGateInterceptor() {
            return authGate;
        }

        @Override
        public void addInterceptors(InterceptorRegistry registry) {
            registry.addInterceptor(authGate).order(Ordered.HIGHEST_PRECEDENCE);
        }

        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE)
        OncePerRequestFilter corsAndRequestIdFilter() {
            AtomicInteger seq = new AtomicInteger();
            return new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(
                        HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                        throws ServletException, IOException {
                    res.setHeader("Access-Control-Allow-Origin", "https://app.example");
                    res.setHeader("X-Request-Id", "req-" + seq.incrementAndGet());
                    chain.doFilter(req, res);
                }
            };
        }

        static final class AuthGateInterceptor implements HandlerInterceptor {
            final AtomicBoolean rejectNext = new AtomicBoolean();

            @Override
            public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler)
                    throws IOException {
                if (rejectNext.getAndSet(false)) {
                    res.sendRedirect("/login");
                    return false;
                }
                return true;
            }
        }
    }

    @Service
    static class FailingTxService {
        private final JdbcTemplate jdbc;

        FailingTxService(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Transactional
        public void insertAndFail(String id) {
            jdbc.update("INSERT INTO items (id) VALUES (?)", id);
            throw new IllegalStateException("service failure");
        }
    }

    @RestController
    static class TestController {

        private final JdbcTemplate jdbc;
        private final FailingTxService failingTxService;
        private final AtomicInteger calls = new AtomicInteger();

        TestController(JdbcTemplate jdbc, FailingTxService failingTxService) {
            this.jdbc = jdbc;
            this.failingTxService = failingTxService;
        }

        void reset() {
            calls.set(0);
        }

        int calls() {
            return calls.get();
        }

        @PostMapping("/plain/async")
        public CompletableFuture<String> plainAsync(@RequestBody String body) {
            return CompletableFuture.supplyAsync(() -> "async-ok");
        }

        @PostMapping("/plain/stream")
        public StreamingResponseBody plainStream(@RequestBody String body) {
            return out -> out.write("streamed-chunks".getBytes(StandardCharsets.UTF_8));
        }

        @PostMapping("/plain/large")
        public String plainLarge(@RequestBody String body) {
            return "len=" + body.length();
        }

        @PostMapping("/idem/void-body")
        @Idempotent
        public void voidBody(HttpServletResponse res) throws IOException {
            calls.incrementAndGet();
            res.setStatus(202);
            res.setContentType("text/plain;charset=UTF-8");
            res.getOutputStream().write("direct-written".getBytes(StandardCharsets.UTF_8));
        }

        @PostMapping(value = "/idem/json-string", produces = MediaType.APPLICATION_JSON_VALUE)
        @Idempotent
        public String jsonString(HttpServletResponse res) {
            calls.incrementAndGet();
            res.setHeader("X-Handler-Tag", "from-handler");
            return "{\"raw\":true}";
        }

        @PostMapping("/idem/problem")
        @Idempotent
        public ProblemDetail problem() {
            calls.incrementAndGet();
            return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "already exists");
        }

        @PostMapping("/idem/insert-then-503")
        @Idempotent
        public ResponseEntity<String> insertThen503() {
            int n = calls.incrementAndGet();
            jdbc.update("INSERT INTO items (id) VALUES (?)", "item-" + n);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body("try later");
        }

        @PostMapping("/idem/catch-service-fail")
        @Idempotent
        public ResponseEntity<String> catchServiceFail() {
            try {
                failingTxService.insertAndFail("caught-1");
                return ResponseEntity.ok("ok");
            } catch (IllegalStateException e) {
                return ResponseEntity.unprocessableContent().body("handled");
            }
        }

        @PostMapping("/idem/non-tx-big")
        @Idempotent(mode = IdempotencyMode.NON_TRANSACTIONAL)
        public ResponseEntity<String> nonTxBig() {
            calls.incrementAndGet();
            return ResponseEntity.status(HttpStatus.CREATED).body("x".repeat(512));
        }
    }
}
