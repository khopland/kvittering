package io.github.khopland.kvittering.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.khopland.kvittering.ClaimResult;
import io.github.khopland.kvittering.IdempotencyKey;
import io.github.khopland.kvittering.IdempotencyMode;
import io.github.khopland.kvittering.Kvittering;
import io.github.khopland.kvittering.OnConcurrent;
import io.github.khopland.kvittering.RequestFingerprint;
import io.github.khopland.kvittering.test.MutableClock;
import io.github.khopland.kvittering.test.TestDatabase;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;

@SpringBootTest(
        classes = {
            KvitteringSpringBootIntegrationTest.TestApp.class,
            KvitteringSpringBootIntegrationTest.TestOrderController.class
        },
        properties = {
            "kvittering.sweep-interval=0s",
            "kvittering.max-request-body-bytes=1024",
            "spring.flyway.enabled=false",
            "spring.liquibase.enabled=false"
        })
@AutoConfigureMockMvc
class KvitteringSpringBootIntegrationTest {

    private static final TestDatabase DB = TestDatabase.create();
    private static final MutableClock CLOCK = MutableClock.fixedUtc();

    @AfterAll
    static void tearDownDb() {
        DB.close();
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    Kvittering kvittering;

    @Autowired
    TestOrderController controller;

    @BeforeEach
    void resetState() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS orders (id TEXT PRIMARY KEY, item TEXT NOT NULL)");
        jdbc.execute("TRUNCATE TABLE orders");
        jdbc.execute("TRUNCATE TABLE kvittering.record");
        controller.reset();
    }

    @Test
    void transactionalCreateCommitsAtomicallyAndReplaysWithoutReinvokingController() throws Exception {
        String body = "{\"item\":\"coffee\"}";

        mockMvc.perform(post("/api/orders")
                        .header("Idempotency-Key", "ord-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/orders/order-1"))
                .andExpect(header().string("X-Custom", "kept"))
                .andExpect(header().doesNotExist("Idempotency-Replayed"))
                .andExpect(jsonPath("$.id").value("order-1"))
                .andExpect(jsonPath("$.item").value("coffee"));

        assertThat(orderCount()).isEqualTo(1);
        assertThat(controller.invocations()).isEqualTo(1);

        // Replay with same key (also verify RFC 8941 quoted header matches!)
        mockMvc.perform(post("/api/orders")
                        .header("Idempotency-Key", "\"ord-1\"")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/orders/order-1"))
                .andExpect(header().string("X-Custom", "kept"))
                .andExpect(header().doesNotExist("Set-Cookie"))
                .andExpect(header().string("Idempotency-Replayed", "true"))
                .andExpect(jsonPath("$.id").value("order-1"))
                .andExpect(jsonPath("$.item").value("coffee"));

        assertThat(orderCount()).isEqualTo(1);
        assertThat(controller.invocations()).isEqualTo(1);
    }

    @Test
    void failureRollsBackDomainWriteAndReleasesKeyForRetry() throws Exception {
        controller.setFailNext(true);

        assertThatThrownBy(() -> mockMvc.perform(post("/api/orders")
                .header("Idempotency-Key", "ord-fail")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"item\":\"tea\"}")))
                .hasRootCauseMessage("boom");

        // Domain write rolled back AND idempotency lock released
        assertThat(orderCount()).isZero();
        assertThat(kvittering.admin().inspect(IdempotencyKey.of("anonymous:POST:/api/orders", "ord-fail"))).isEmpty();

        // Retry with the exact same key now succeeds
        mockMvc.perform(post("/api/orders")
                        .header("Idempotency-Key", "ord-fail")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"item\":\"tea\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist("Idempotency-Replayed"))
                .andExpect(jsonPath("$.item").value("tea"));

        assertThat(orderCount()).isEqualTo(1);
    }

    @Test
    void fenceLossBeforeCommitRollsBackDomainWriteAndReturns409() throws Exception {
        String payload = "{\"item\":\"fenced\"}";
        controller.setOnBeforeReturn(() -> {
            // Simulate lease expiring and another node taking over the claim before this tx commits
            CLOCK.advance(Duration.ofSeconds(60));
            RequestFingerprint fp = RequestFingerprint.builder()
                    .method("POST")
                    .path("/api/orders")
                    .query(null)
                    .body(payload.getBytes(StandardCharsets.UTF_8))
                    .build();
            ClaimResult takenOver = kvittering.claim(
                    IdempotencyKey.of("anonymous:POST:/api/orders", "ord-fence"),
                    fp,
                    Duration.ofSeconds(30),
                    Duration.ofHours(1));
            assertThat(takenOver).isInstanceOf(ClaimResult.Claimed.class);
        });

        mockMvc.perform(post("/api/orders")
                        .header("Idempotency-Key", "ord-fence")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isConflict())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.title").value("Idempotency Lease Expired"));

        // CRITICAL GUARANTEE: stale node's domain insert MUST have been rolled back!
        assertThat(orderCount()).isZero();
    }

    @Test
    void returns422OnFingerprintMismatchAnd400OnMissingRequiredKey() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"item\":\"no-key\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("Invalid Idempotency-Key"));

        mockMvc.perform(post("/api/orders")
                        .header("Idempotency-Key", "ord-fp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"item\":\"first\"}"))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/orders")
                        .header("Idempotency-Key", "ord-fp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"item\":\"different\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.title").value("Idempotency-Key Fingerprint Mismatch"));
    }

    @Test
    void isolatesKeysAcrossDifferentPrincipals() throws Exception {
        Principal alice = () -> "alice";
        Principal bob = () -> "bob";

        mockMvc.perform(post("/api/orders")
                        .principal(alice)
                        .header("Idempotency-Key", "shared-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"item\":\"alice-order\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.item").value("alice-order"));

        // Bob uses the exact same key -> must NOT replay Alice's order!
        mockMvc.perform(post("/api/orders")
                        .principal(bob)
                        .header("Idempotency-Key", "shared-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"item\":\"bob-order\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist("Idempotency-Replayed"))
                .andExpect(jsonPath("$.item").value("bob-order"));

        assertThat(orderCount()).isEqualTo(2);
    }

    @Test
    void optionalIdempotencyPassesThroughWithoutHeader() throws Exception {
        mockMvc.perform(post("/api/orders/optional")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"item\":\"a\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("opt-1"));

        mockMvc.perform(post("/api/orders/optional")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"item\":\"a\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("opt-2"));
    }

    @Test
    void concurrentWaitModeReplaysOnceFirstRequestCommits() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        controller.setOnBeforeReturn(() -> {
            entered.countDown();
            try {
                assertThat(proceed.await(5, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<MvcResult> first = exec.submit(() -> mockMvc.perform(post("/api/orders/wait")
                            .header("Idempotency-Key", "ord-wait")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"item\":\"wait\"}"))
                    .andReturn());

            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            Future<MvcResult> second = exec.submit(() -> mockMvc.perform(post("/api/orders/wait")
                            .header("Idempotency-Key", "ord-wait")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"item\":\"wait\"}"))
                    .andReturn());

            // Give second request a moment to enter WAIT, then release the first
            Thread.sleep(100);
            proceed.countDown();

            MvcResult r1 = first.get(5, TimeUnit.SECONDS);
            MvcResult r2 = second.get(5, TimeUnit.SECONDS);

            assertThat(r1.getResponse().getStatus()).isEqualTo(201);
            assertThat(r1.getResponse().getHeader("Idempotency-Replayed")).isNull();

            assertThat(r2.getResponse().getStatus()).isEqualTo(201);
            assertThat(r2.getResponse().getHeader("Idempotency-Replayed")).isEqualTo("true");
            assertThat(r2.getResponse().getContentAsString()).isEqualTo(r1.getResponse().getContentAsString());
            assertThat(orderCount()).isEqualTo(1);
        }
    }

    @Test
    void nonTransactionalModeCapturesAndReplaysResponse() throws Exception {
        mockMvc.perform(post("/api/orders/external")
                        .header("Idempotency-Key", "ext-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"item\":\"webhook\"}"))
                .andExpect(status().isAccepted())
                .andExpect(header().string("X-External", "yes"))
                .andExpect(header().doesNotExist("Idempotency-Replayed"))
                .andExpect(jsonPath("$.id").value("ext-1"));

        mockMvc.perform(post("/api/orders/external")
                        .header("Idempotency-Key", "ext-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"item\":\"webhook\"}"))
                .andExpect(status().isAccepted())
                .andExpect(header().string("X-External", "yes"))
                .andExpect(header().string("Idempotency-Replayed", "true"))
                .andExpect(jsonPath("$.id").value("ext-1"));

        assertThat(controller.invocations()).isEqualTo(1);
    }

    @Test
    void rejectsOversizedRequestBodyWith413AndAllowsReclaimAfterTtl() throws Exception {
        String oversized = "{\"item\":\"" + "a".repeat(2048) + "\"}";
        mockMvc.perform(post("/api/orders")
                        .header("Idempotency-Key", "too-big")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(oversized))
                .andExpect(status().isContentTooLarge());

        // Short TTL endpoint: 5m
        mockMvc.perform(post("/api/orders/short-ttl")
                        .header("Idempotency-Key", "ttl-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"item\":\"v1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("short-1"));

        CLOCK.advance(Duration.ofMinutes(6));

        mockMvc.perform(post("/api/orders/short-ttl")
                        .header("Idempotency-Key", "ttl-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"item\":\"v2\"}"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Idempotency-Replayed"))
                .andExpect(jsonPath("$.id").value("short-2"));
    }

    @Test
    void endpointValidatorRejectsSafeMethodsUnrestrictedMappingsAsyncTypesAndInvalidDurations() {
        assertValidatorFails(InvalidGetController.class, "@Idempotent must not be used on safe HTTP method GET");
        assertValidatorFails(InvalidUnrestrictedController.class, "requires an explicit mutating HTTP method");
        assertValidatorFails(InvalidAsyncController.class, "does not support async or streaming return type");
        assertValidatorFails(InvalidStreamingController.class, "does not support async or streaming return type");
        assertValidatorFails(InvalidTtlController.class, "Invalid @Idempotent ttl duration");
    }

    @Test
    void transactionalEndpointRejectsMismatchedDataSourceBeforeRunningHandler() throws Exception {
        // C3 regression: if PlatformTransactionManager does not manage Kvittering's DataSource,
        // fail before handler code runs so a receipt can never autocommit separately from domain writes.
        try (TestDatabase otherDb = TestDatabase.create()) {
            var txManager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(otherDb.dataSource());
            var method = TestOrderController.class.getMethod("createOptional", CreateOrder.class);
            var hm = new org.springframework.web.method.HandlerMethod(controller, method);
            var invocable = new KvitteringInvocableHandlerMethod(
                    hm,
                    new org.springframework.beans.factory.support.StaticListableBeanFactory(
                            java.util.Map.of("k", kvittering)).getBeanProvider(Kvittering.class),
                    new org.springframework.beans.factory.support.StaticListableBeanFactory(
                            java.util.Map.of("tm", txManager)).getBeanProvider(
                                    org.springframework.transaction.PlatformTransactionManager.class),
                    new org.springframework.beans.factory.support.StaticListableBeanFactory(
                            java.util.Map.of("c", new DefaultResponseClassifier(false))).getBeanProvider(ResponseClassifier.class),
                    new org.springframework.beans.factory.support.StaticListableBeanFactory(
                            java.util.Map.of("h", new DefaultHeaderFilter())).getBeanProvider(HeaderFilter.class),
                    DB.dataSource());

            var mockReq = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/orders/optional");
            var mockRes = new org.springframework.web.util.ContentCachingResponseWrapper(
                    new org.springframework.mock.web.MockHttpServletResponse());
            ActiveClaim claim = new ActiveClaim(
                    IdempotencyKey.of("scope", "c3-key"),
                    java.util.UUID.randomUUID(),
                    Duration.ofHours(1),
                    IdempotencyMode.TRANSACTIONAL,
                    mockRes,
                    null);
            mockReq.setAttribute(ActiveClaim.REQUEST_ATTRIBUTE, claim);

            assertThatThrownBy(() -> invocable.invokeAndHandle(
                            new org.springframework.web.context.request.ServletWebRequest(mockReq, mockRes),
                            new org.springframework.web.method.support.ModelAndViewContainer()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("does not manage Kvittering's DataSource");
            assertThat(controller.invocations()).isZero();
        }
    }

    private static void assertValidatorFails(Class<?> controllerClass, String expectedMessage) {
        try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
            ctx.setServletContext(new MockServletContext());
            ctx.register(controllerClass);
            ctx.register(org.springframework.web.servlet.config.annotation.DelegatingWebMvcConfiguration.class);
            ctx.register(KvitteringEndpointValidator.class);
            assertThatThrownBy(ctx::refresh).hasMessageContaining(expectedMessage);
        }
    }

    private int orderCount() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM orders", Integer.class);
        return count != null ? count : 0;
    }

    @Configuration
    @EnableAutoConfiguration
    static class TestApp {
        @Bean
        @Primary
        DataSource dataSource() {
            return DB.dataSource();
        }

        @Bean
        Clock clock() {
            return CLOCK;
        }
    }

    record CreateOrder(String item) {}

    record OrderView(String id, String item) {}

    @RestController
    @RequestMapping("/api/orders")
    static class TestOrderController {

        private final JdbcTemplate jdbc;
        private final AtomicInteger invocations = new AtomicInteger();
        private final AtomicBoolean failNext = new AtomicBoolean();
        private volatile Runnable onBeforeReturn = () -> {};

        TestOrderController(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        void reset() {
            invocations.set(0);
            failNext.set(false);
            onBeforeReturn = () -> {};
        }

        int invocations() {
            return invocations.get();
        }

        void setFailNext(boolean fail) {
            failNext.set(fail);
        }

        void setOnBeforeReturn(Runnable callback) {
            this.onBeforeReturn = callback;
        }

        @PostMapping
        @Idempotent
        @Transactional
        public ResponseEntity<OrderView> create(
                @RequestBody CreateOrder req, HttpServletResponse response) {
            int n = invocations.incrementAndGet();
            String id = "order-" + n;
            jdbc.update("INSERT INTO orders (id, item) VALUES (?, ?)", id, req.item());
            response.addHeader("Set-Cookie", "session=secret; HttpOnly");
            response.addHeader("X-Custom", "kept");
            if (failNext.getAndSet(false)) {
                throw new IllegalStateException("boom");
            }
            onBeforeReturn.run();
            return ResponseEntity.created(URI.create("/api/orders/" + id))
                    .body(new OrderView(id, req.item()));
        }

        @PostMapping("/wait")
        @Idempotent(onConcurrent = OnConcurrent.WAIT, waitTimeout = "5s")
        public ResponseEntity<OrderView> createWait(@RequestBody CreateOrder req) {
            int n = invocations.incrementAndGet();
            String id = "wait-" + n;
            jdbc.update("INSERT INTO orders (id, item) VALUES (?, ?)", id, req.item());
            onBeforeReturn.run();
            return ResponseEntity.created(URI.create("/api/orders/" + id))
                    .body(new OrderView(id, req.item()));
        }

        @PostMapping("/optional")
        @Idempotent(required = false)
        public OrderView createOptional(@RequestBody CreateOrder req) {
            int n = invocations.incrementAndGet();
            return new OrderView("opt-" + n, req.item());
        }

        @PostMapping("/external")
        @Idempotent(mode = IdempotencyMode.NON_TRANSACTIONAL)
        public ResponseEntity<OrderView> createExternal(@RequestBody CreateOrder req) {
            int n = invocations.incrementAndGet();
            return ResponseEntity.accepted()
                    .header("X-External", "yes")
                    .body(new OrderView("ext-" + n, req.item()));
        }

        @PostMapping("/short-ttl")
        @Idempotent(ttl = "5m")
        public OrderView createShortTtl(@RequestBody CreateOrder req) {
            int n = invocations.incrementAndGet();
            return new OrderView("short-" + n, req.item());
        }
    }

    @RestController
    static class InvalidGetController {
        @GetMapping("/bad")
        @Idempotent
        public String bad() {
            return "nope";
        }
    }

    @RestController
    static class InvalidUnrestrictedController {
        @RequestMapping("/unrestricted")
        @Idempotent
        public String bad() {
            return "nope";
        }
    }

    @RestController
    static class InvalidAsyncController {
        @PostMapping("/async")
        @Idempotent
        public java.util.concurrent.CompletableFuture<String> bad() {
            return java.util.concurrent.CompletableFuture.completedFuture("nope");
        }
    }

    @RestController
    static class InvalidStreamingController {
        @PostMapping("/stream")
        @Idempotent
        public org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody bad() {
            return out -> {};
        }
    }

    @RestController
    static class InvalidTtlController {
        @PostMapping("/bad-ttl")
        @Idempotent(ttl = "not-a-duration")
        public String bad() {
            return "nope";
        }
    }
}
