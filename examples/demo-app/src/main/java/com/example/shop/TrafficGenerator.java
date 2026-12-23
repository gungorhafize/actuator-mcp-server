package com.example.shop;

import java.util.concurrent.ThreadLocalRandom;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Calls the shop's own endpoints from a few threads, so its metrics have something to show. */
@Component
@ConditionalOnProperty(name = "shop.traffic.enabled", havingValue = "true")
public class TrafficGenerator {

    private static final int CLIENTS = 6;

    private final RestClient http;

    public TrafficGenerator(@Value("${server.port}") int port) {
        this.http = RestClient.create("http://localhost:" + port);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        for (int i = 0; i < CLIENTS; i++) {
            Thread t = new Thread(this::loop, "traffic-" + i);
            t.setDaemon(true);
            t.start();
        }
    }

    private void loop() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        while (true) {
            try {
                int pick = random.nextInt(100);
                if (pick < 45) {
                    http.get().uri("/api/orders").retrieve().toBodilessEntity();
                } else if (pick < 65) {
                    http.get().uri("/api/orders/{id}", random.nextInt(1, 9)).retrieve().toBodilessEntity();
                } else if (pick < 80) {
                    http.post().uri("/api/payments").retrieve().toBodilessEntity();
                } else if (pick < 90) {
                    http.get().uri("/api/inventory").retrieve().toBodilessEntity();
                } else {
                    http.get().uri("/api/reports/daily").retrieve().toBodilessEntity();
                }
            } catch (RuntimeException e) {
                // 4xx and 5xx are part of the demo
            }
            try {
                Thread.sleep(random.nextInt(100, 400));
            } catch (InterruptedException e) {
                return;
            }
        }
    }
}
