package com.example.shop;

import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class ReportService {

    private final JdbcTemplate jdbc;

    public ReportService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> daily() {
        return jdbc.execute((java.sql.Connection connection) -> {
            // Pretend this is a query without an index: it holds the connection the whole time.
            sleep(ThreadLocalRandom.current().nextInt(1500, 3000));
            try (var st = connection.createStatement();
                    var rs = st.executeQuery("SELECT COUNT(*), SUM(total) FROM orders")) {
                rs.next();
                return Map.<String, Object>of("orders", rs.getInt(1), "revenue", rs.getBigDecimal(2));
            }
        });
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
