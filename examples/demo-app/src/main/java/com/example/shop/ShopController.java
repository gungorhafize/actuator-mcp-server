package com.example.shop;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** A small shop with a problem on purpose in most endpoints. */
@RestController
public class ShopController {

    private final JdbcTemplate jdbc;
    private final ReportService reports;
    private final InventoryService inventory;

    public ShopController(JdbcTemplate jdbc, ReportService reports, InventoryService inventory) {
        this.jdbc = jdbc;
        this.reports = reports;
        this.inventory = inventory;
    }

    /** Fast and healthy. */
    @GetMapping("/api/orders")
    public List<Map<String, Object>> orders() {
        return jdbc.queryForList("SELECT * FROM orders ORDER BY id");
    }

    /** Fast; ids above 5 are 404s (client errors). */
    @GetMapping("/api/orders/{id}")
    public Map<String, Object> order(@PathVariable int id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM orders WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No order " + id);
        }
        return rows.get(0);
    }

    /** Slow: a "heavy query" that keeps a database connection for 1.5 to 3 seconds. */
    @GetMapping("/api/reports/daily")
    public Map<String, Object> dailyReport() {
        return reports.daily();
    }

    /** Fails about one time in four, like a flaky payment provider. */
    @PostMapping("/api/payments")
    public Map<String, Object> pay() {
        if (ThreadLocalRandom.current().nextInt(4) == 0) {
            throw new IllegalStateException("Payment provider timed out");
        }
        return Map.of("status", "PAID");
    }

    /** Every call waits for one shared lock, so concurrent calls queue up as BLOCKED threads. */
    @GetMapping("/api/inventory")
    public Map<String, Object> stock() {
        return inventory.count();
    }
}
