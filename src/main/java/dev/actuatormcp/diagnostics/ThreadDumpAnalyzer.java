package dev.actuatormcp.diagnostics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.springframework.stereotype.Component;

import dev.actuatormcp.client.ActuatorClient;
import tools.jackson.databind.JsonNode;

/**
 * Summarizes the {@code threaddump} endpoint instead of returning hundreds of stack traces: threads per state,
 * deadlocks, who blocks whom, and where threads are inside the application's own code.
 */
@Component
public class ThreadDumpAnalyzer {

    /** Frames from these packages are libraries or the JDK, not the application's own code. */
    static final List<String> LIBRARY_PACKAGES = List.of("java.", "javax.", "jdk.", "sun.", "com.sun.",
            "jakarta.", "org.springframework.", "org.apache.", "org.eclipse.", "io.undertow.", "io.netty.",
            "reactor.", "io.micrometer.", "ch.qos.", "org.slf4j.", "com.zaxxer.", "org.hibernate.",
            "com.fasterxml.", "tools.jackson.", "kotlin.", "kotlinx.", "org.jboss.", "org.postgresql.",
            "com.mysql.", "oracle.", "org.h2.", "io.grpc.", "okhttp3.", "org.junit.");

    static final List<String> JDK_PACKAGES = List.of("java.", "javax.", "jdk.", "sun.", "com.sun.");

    static final int MAX_HOTSPOTS = 10;
    static final int MAX_NAMES = 5;

    private final ActuatorClient client;

    public ThreadDumpAnalyzer(ActuatorClient client) {
        this.client = client;
    }

    /**
     * @param byState      thread count per state (RUNNABLE, BLOCKED, WAITING, TIMED_WAITING, ...)
     * @param deadlocks    each a cycle of threads waiting for one another's locks
     * @param blocked      threads waiting to enter a monitor, with the lock and its owner
     * @param inApplication where threads are inside the application's own code, the most crowded place first
     */
    public record Summary(String app, int threads, Map<String, Integer> byState, List<List<String>> deadlocks,
            List<Blocked> blocked, List<Hotspot> inApplication) {
    }

    public record Blocked(String thread, String waitingFor, String heldBy, String at) {
    }

    /**
     * @param method   the first application method on the stack, e.g. com.example.ReportService.build
     * @param lines    where in that method the threads are, e.g. ReportService.java:42
     * @param calling  what the threads are doing in there: the first library frame on the stack (e.g. a
     *                 connection pool's borrow), or the top frame (e.g. Thread.sleep)
     */
    public record Hotspot(String method, List<String> lines, int threads, Map<String, Integer> states,
            String calling, List<String> threadNames) {
    }

    public Summary summarize(String app) {
        String name = client.resolve(app);
        return summarize(name, client.get(name, "threaddump"));
    }

    static Summary summarize(String app, JsonNode root) {
        Map<String, Integer> byState = new TreeMap<>();
        List<Blocked> blocked = new ArrayList<>();
        Map<Long, Long> waitsFor = new HashMap<>();
        Map<Long, String> names = new HashMap<>();
        Map<String, HotspotBuilder> hotspots = new LinkedHashMap<>();
        int count = 0;
        for (JsonNode t : root.path("threads")) {
            count++;
            String threadName = t.path("threadName").asString("?");
            String state = t.path("threadState").asString("UNKNOWN");
            long id = t.path("threadId").asLong();
            names.put(id, threadName);
            byState.merge(state, 1, Integer::sum);
            JsonNode stack = t.path("stackTrace");
            if ("BLOCKED".equals(state)) {
                blocked.add(new Blocked(threadName, t.path("lockName").asString(null),
                        t.path("lockOwnerName").asString(null), stack.size() > 0 ? frame(stack.get(0)) : null));
            }
            if (t.path("lockOwnerId").asLong(-1) >= 0) {
                waitsFor.put(id, t.path("lockOwnerId").asLong());
            }
            JsonNode appFrame = firstApplicationFrame(stack);
            if (appFrame != null) {
                hotspots.computeIfAbsent(method(appFrame), HotspotBuilder::new)
                        .add(threadName, state, line(appFrame), calling(stack));
            }
        }
        List<Hotspot> inApplication = hotspots.values().stream()
                .sorted(Comparator.comparingInt((HotspotBuilder h) -> h.threads).reversed())
                .limit(MAX_HOTSPOTS)
                .map(HotspotBuilder::build)
                .toList();
        return new Summary(app, count, byState, deadlocks(waitsFor, names), blocked, inApplication);
    }

    /** Cycles in the "waits for a lock held by" graph. Each thread waits for at most one owner. */
    static List<List<String>> deadlocks(Map<Long, Long> waitsFor, Map<Long, String> names) {
        List<List<String>> cycles = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (Long start : waitsFor.keySet()) {
            List<Long> path = new ArrayList<>();
            Long current = start;
            while (current != null && !seen.contains(current) && !path.contains(current)) {
                path.add(current);
                current = waitsFor.get(current);
            }
            if (current != null && path.contains(current)) {
                List<String> cycle = new ArrayList<>();
                for (Long id : path.subList(path.indexOf(current), path.size())) {
                    cycle.add(names.getOrDefault(id, "thread " + id));
                }
                cycles.add(cycle);
            }
            seen.addAll(path);
        }
        return cycles;
    }

    static JsonNode firstApplicationFrame(JsonNode stack) {
        for (JsonNode f : stack) {
            String cls = f.path("className").asString("");
            if (!cls.isEmpty() && LIBRARY_PACKAGES.stream().noneMatch(cls::startsWith)) {
                return f;
            }
        }
        return null;
    }

    static String method(JsonNode f) {
        return f.path("className").asString("?") + "." + f.path("methodName").asString("?");
    }

    static String line(JsonNode f) {
        String file = f.path("fileName").asString(null);
        int line = f.path("lineNumber").asInt(-1);
        return file == null ? "Unknown Source" : line >= 0 ? file + ":" + line : file;
    }

    /** The first frame from the top outside the JDK, unless that is application code; else the top frame. */
    static String calling(JsonNode stack) {
        for (JsonNode f : stack) {
            String cls = f.path("className").asString("");
            if (JDK_PACKAGES.stream().anyMatch(cls::startsWith)) {
                continue;
            }
            if (LIBRARY_PACKAGES.stream().anyMatch(cls::startsWith)) {
                return frame(f);
            }
            break;
        }
        return frame(stack.get(0));
    }

    static String frame(JsonNode f) {
        return method(f) + "(" + line(f) + ")";
    }

    private static final class HotspotBuilder {
        final String method;
        final Set<String> lines = new java.util.TreeSet<>();
        int threads;
        final Map<String, Integer> states = new TreeMap<>();
        final Map<String, Integer> calling = new HashMap<>();
        final List<String> names = new ArrayList<>();

        HotspotBuilder(String method) {
            this.method = method;
        }

        void add(String name, String state, String line, String top) {
            threads++;
            lines.add(line);
            states.merge(state, 1, Integer::sum);
            calling.merge(top, 1, Integer::sum);
            if (names.size() < MAX_NAMES) {
                names.add(name);
            }
        }

        Hotspot build() {
            String top = calling.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey)
                    .orElse(null);
            return new Hotspot(method, new ArrayList<>(lines), threads, states, top, names);
        }
    }
}
