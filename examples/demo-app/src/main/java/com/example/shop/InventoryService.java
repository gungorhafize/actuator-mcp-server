package com.example.shop;

import java.util.Map;

import org.springframework.stereotype.Service;

@Service
public class InventoryService {

    private int checks;

    /** synchronized and slow: only one request at a time, the others wait as BLOCKED threads. */
    public synchronized Map<String, Object> count() {
        checks++;
        long end = System.currentTimeMillis() + 800;
        while (System.currentTimeMillis() < end) {
            Math.sqrt(System.nanoTime()); // busy work while holding the lock
        }
        return Map.of("items", 42, "checks", checks);
    }
}
