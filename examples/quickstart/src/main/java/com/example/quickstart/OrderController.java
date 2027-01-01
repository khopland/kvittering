package com.example.quickstart;

import io.github.khopland.kvittering.OnConcurrent;
import io.github.khopland.kvittering.spring.Idempotent;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final JdbcClient jdbc;

    public OrderController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record CreateOrder(String item, int amountOre) {}

    public record Order(UUID id, String item, int amountOre, Instant createdAt) {}

    @GetMapping
    public List<Order> list() {
        return jdbc.sql("SELECT id, item, amount_ore, created_at FROM orders ORDER BY created_at DESC")
                .query(Order.class)
                .list();
    }

    @PostMapping
    @Idempotent(ttl = "24h", onConcurrent = OnConcurrent.WAIT)
    public ResponseEntity<Order> create(@RequestBody CreateOrder request) {
        UUID id = UUID.randomUUID();
        Instant now = Instant.now();
        jdbc.sql("INSERT INTO orders (id, item, amount_ore, created_at) VALUES (:id, :item, :amount, :createdAt)")
                .param("id", id)
                .param("item", request.item())
                .param("amount", request.amountOre())
                .param("createdAt", java.time.OffsetDateTime.ofInstant(now, java.time.ZoneOffset.UTC))
                .update();

        Order created = new Order(id, request.item(), request.amountOre(), now);
        return ResponseEntity.created(URI.create("/api/orders/" + id)).body(created);
    }
}
