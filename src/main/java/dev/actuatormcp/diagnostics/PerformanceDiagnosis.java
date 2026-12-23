package dev.actuatormcp.diagnostics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Component;

import dev.actuatormcp.client.ActuatorClient;
import dev.actuatormcp.client.ActuatorException;
import dev.actuatormcp.diagnostics.Finding.Severity;

/**
 * Answers "why is my application slow or failing?" from one pass over its health and metrics. Each check
 * compares a reading with a threshold and explains what it found; a metric the application does not publish
 * (no database pool, not a web application) is skipped and listed.
 */
@Component
public class PerformanceDiagnosis {

    static final double HEAP_WARNING = 0.85;
    static final double HEAP_CRITICAL = 0.95;
    static final double HEAP_AFTER_GC_WARNING = 0.80;
    static final double GC_SHARE_WARNING = 0.10;
    static final double GC_SHARE_CRITICAL = 0.25;
    static final double GC_PAUSE_WARNING_S = 1.0;
    static final double CPU_WARNING = 0.75;
    static final double CPU_CRITICAL = 0.90;
    static final double POOL_BUSY_WARNING = 0.90;
    static final double ERROR_RATE_CRITICAL = 0.05;
    static final long ERROR_RATE_MIN_REQUESTS = 20;
    static final double SLOW_AVERAGE_MS = 1000;
    static final double SLOW_MAX_MS = 5000;
    static final double JUST_STARTED_S = 120;

    private final ActuatorClient client;
    private final HealthService health;
    private final Metrics metrics;
    private final HttpStats http;

    public PerformanceDiagnosis(ActuatorClient client, HealthService health, Metrics metrics, HttpStats http) {
        this.client = client;
        this.health = health;
        this.metrics = metrics;
        this.http = http;
    }

    /**
     * @param verdict          one sentence: how many problems, and the most serious one
     * @param findings         most serious first
     * @param readings         the numbers that were checked, in words
     * @param slowestEndpoints up to five endpoints with the highest average time
     * @param notChecked       what could not be read, and why
     */
    public record Report(String app, String verdict, List<Finding> findings, Map<String, String> readings,
            List<HttpStats.EndpointStat> slowestEndpoints, List<String> notChecked) {
    }

    public Report diagnose(String app) {
        String name = client.resolve(app);
        Run run = new Run(name);
        run.health();
        Set<String> names = run.metricNames();
        if (names != null) {
            run.uptime(names);
            run.memory(names);
            run.gc(names);
            run.cpu(names);
            run.threads(names);
            run.database(names);
            run.http(names);
        }
        if (run.readings.isEmpty() && run.findings.isEmpty()) {
            // Nothing answered: "no problems found" would be wrong.
            throw new ActuatorException("Nothing could be read from " + name + ". "
                    + String.join(" ", run.notChecked));
        }
        run.findings.sort(Comparator.comparing(Finding::severity));
        return new Report(name, verdict(run.findings), run.findings, run.readings, run.slowest, run.notChecked);
    }

    static String verdict(List<Finding> findings) {
        long critical = findings.stream().filter(f -> f.severity() == Severity.CRITICAL).count();
        long warnings = findings.stream().filter(f -> f.severity() == Severity.WARNING).count();
        if (critical + warnings == 0) {
            return "No problems found in the signals that were checked.";
        }
        return critical + " critical, " + warnings + " warning" + (warnings == 1 ? "" : "s")
                + ". Most serious: " + findings.get(0).message();
    }

    /** One diagnosis: the readings and findings collected so far. */
    private final class Run {

        final String app;
        final List<Finding> findings = new ArrayList<>();
        final Map<String, String> readings = new LinkedHashMap<>();
        final List<String> notChecked = new ArrayList<>();
        List<HttpStats.EndpointStat> slowest = List.of();
        double uptimeSeconds = -1;

        Run(String app) {
            this.app = app;
        }

        void add(Severity severity, String area, String message, String evidence, String next) {
            findings.add(new Finding(severity, area, message, evidence, next));
        }

        Optional<Double> value(Set<String> names, String metric, String statistic, String... tags) {
            if (!names.contains(metric)) {
                return Optional.empty();
            }
            return metrics.read(app, metric, tags).flatMap(s -> s.stat(statistic));
        }

        void health() {
            try {
                HealthReport h = health.health(app);
                readings.put("health", h.status() + (h.problems().isEmpty() ? "" : " (" + String.join(", ",
                        h.problems()) + " not UP)"));
                if (!"UP".equals(h.status())) {
                    String parts = h.problems().isEmpty() ? "details are hidden" : String.join(", ", h.problems())
                            + " " + (h.problems().size() == 1 ? "is" : "are") + " not UP";
                    add(Severity.CRITICAL, "health", "Health is " + h.status() + ": " + parts + ".",
                            "status " + h.status(), h.hint() != null ? h.hint() : "Call get_health for details.");
                }
            } catch (ActuatorException e) {
                notChecked.add("health: " + e.getMessage());
            }
        }

        Set<String> metricNames() {
            try {
                return new HashSet<>(metrics.names(app));
            } catch (ActuatorException e) {
                notChecked.add("metrics: " + e.getMessage());
                return null;
            }
        }

        void uptime(Set<String> names) {
            value(names, "process.uptime", "VALUE").ifPresent(s -> {
                uptimeSeconds = s;
                readings.put("uptime", duration(s));
                if (s < JUST_STARTED_S) {
                    add(Severity.INFO, "uptime", "The application started " + duration(s) + " ago; the JVM is "
                            + "still warming up, so timings may be higher than usual.", "uptime " + duration(s),
                            null);
                }
            });
        }

        void memory(Set<String> names) {
            Optional<Double> used = value(names, "jvm.memory.used", "VALUE", "area:heap");
            Optional<Double> max = value(names, "jvm.memory.max", "VALUE", "area:heap");
            if (used.isEmpty()) {
                notChecked.add("memory: no jvm.memory.used metric");
                return;
            }
            if (max.isPresent() && max.get() > 0) {
                double ratio = used.get() / max.get();
                String evidence = mb(used.get()) + " used of " + mb(max.get()) + " max (" + pct(ratio) + ")";
                readings.put("heap", evidence);
                if (ratio >= HEAP_CRITICAL) {
                    add(Severity.CRITICAL, "memory", "The heap is almost full (" + pct(ratio) + ").", evidence,
                            "Expect long GC pauses and OutOfMemoryError; raise -Xmx or look for a leak.");
                } else if (ratio >= HEAP_WARNING) {
                    add(Severity.WARNING, "memory", "The heap is " + pct(ratio) + " full.", evidence,
                            "Watch whether it drops after garbage collection.");
                }
            } else {
                readings.put("heap", mb(used.get()) + " used (no maximum set)");
            }
            value(names, "jvm.memory.usage.after.gc", "VALUE", "area:heap").ifPresent(after -> {
                readings.put("heapAfterGc", pct(after) + " of the long-lived pool still used after GC");
                if (after >= HEAP_AFTER_GC_WARNING) {
                    add(Severity.WARNING, "memory", "After garbage collection the heap is still " + pct(after)
                            + " full: live data is close to the limit, a leak or a heap that is too small.",
                            "jvm.memory.usage.after.gc " + pct(after),
                            "Take a heap dump, or check caches and collections that only grow.");
                }
            });
        }

        void gc(Set<String> names) {
            if (!names.contains("jvm.gc.pause")) {
                notChecked.add("gc: no jvm.gc.pause metric");
                return;
            }
            metrics.read(app, "jvm.gc.pause").ifPresent(s -> {
                long count = s.stat("COUNT").orElse(0.0).longValue();
                double total = s.stat("TOTAL_TIME").orElse(0.0);
                double max = s.stat("MAX").orElse(0.0);
                StringBuilder evidence = new StringBuilder(count + " pauses, " + seconds(total) + " in total");
                double share = uptimeSeconds > 0 ? total / uptimeSeconds : -1;
                if (share >= 0) {
                    evidence.append(" (").append(pct(share)).append(" of uptime)");
                }
                evidence.append(", longest recent ").append(ms(max * 1000));
                readings.put("gc", evidence.toString());
                if (share >= GC_SHARE_CRITICAL) {
                    add(Severity.CRITICAL, "gc", "The JVM spends " + pct(share) + " of its time in GC pauses.",
                            evidence.toString(), "The heap is too small for the load, or something allocates "
                                    + "far too much.");
                } else if (share >= GC_SHARE_WARNING) {
                    add(Severity.WARNING, "gc", "The JVM spends " + pct(share) + " of its time in GC pauses.",
                            evidence.toString(), null);
                }
                if (max >= GC_PAUSE_WARNING_S) {
                    add(Severity.WARNING, "gc", "A recent GC pause took " + ms(max * 1000)
                            + "; every request waits during it.", evidence.toString(), null);
                }
            });
        }

        void cpu(Set<String> names) {
            Optional<Double> process = value(names, "process.cpu.usage", "VALUE");
            Optional<Double> system = value(names, "system.cpu.usage", "VALUE");
            if (process.isEmpty()) {
                notChecked.add("cpu: no process.cpu.usage metric");
                return;
            }
            double p = process.get();
            String evidence = "process " + pct(p) + system.map(s -> ", whole machine " + pct(s)).orElse("");
            value(names, "system.cpu.count", "VALUE").ifPresent(c ->
                    readings.put("cpus", String.valueOf(c.longValue())));
            readings.put("cpu", evidence);
            if (p >= CPU_CRITICAL) {
                add(Severity.CRITICAL, "cpu", "The application uses " + pct(p) + " of the CPU.", evidence,
                        "Call get_thread_dump to see what the busy threads run.");
            } else if (p >= CPU_WARNING) {
                add(Severity.WARNING, "cpu", "The application uses " + pct(p) + " of the CPU.", evidence,
                        "Call get_thread_dump to see what the busy threads run.");
            } else if (system.isPresent() && system.get() >= CPU_CRITICAL) {
                add(Severity.WARNING, "cpu", "The machine's CPU is " + pct(system.get()) + " busy, mostly with "
                        + "other processes.", evidence, "Something else on the host competes for the CPU.");
            }
        }

        void threads(Set<String> names) {
            value(names, "jvm.threads.live", "VALUE").ifPresent(live ->
                    readings.put("threads", live.longValue() + " live"));
            value(names, "jvm.threads.states", "VALUE", "state:blocked").ifPresent(blocked -> {
                if (blocked >= 1) {
                    long n = blocked.longValue();
                    add(Severity.WARNING, "threads", n + " thread" + (n == 1 ? " is" : "s are")
                            + " BLOCKED waiting for a lock.", "jvm.threads.states{state=blocked} " + n,
                            "Call get_thread_dump to see which lock and who holds it.");
                }
            });
        }

        void database(Set<String> names) {
            if (!names.contains("hikaricp.connections.active")) {
                notChecked.add("database: no HikariCP connection pool");
                return;
            }
            double active = value(names, "hikaricp.connections.active", "VALUE").orElse(0.0);
            double max = value(names, "hikaricp.connections.max", "VALUE").orElse(0.0);
            double pending = value(names, "hikaricp.connections.pending", "VALUE").orElse(0.0);
            double timeouts = value(names, "hikaricp.connections.timeout", "COUNT").orElse(0.0);
            String evidence = (long) active + " of " + (long) max + " connections in use, " + (long) pending
                    + " waiting, " + (long) timeouts + " timeouts";
            readings.put("connectionPool", evidence);
            if (timeouts >= 1) {
                add(Severity.CRITICAL, "database", (long) timeouts + " requests gave up waiting for a database "
                        + "connection.", evidence, "Find slow queries or connections that are not returned; "
                                + "a bigger pool only helps if the database can take it.");
            }
            if (pending >= 1) {
                add(Severity.WARNING, "database", (long) pending + " threads are waiting for a database "
                        + "connection.", evidence, "The pool is exhausted; check slow queries and the pool size.");
            } else if (max > 0 && active / max >= POOL_BUSY_WARNING) {
                add(Severity.WARNING, "database", "The connection pool is " + pct(active / max) + " busy.",
                        evidence, null);
            }
        }

        void http(Set<String> names) {
            if (!names.contains(HttpStats.METRIC)) {
                notChecked.add("http: no requests recorded yet (or not a web application)");
                return;
            }
            Optional<HttpStats.Summary> summary = http.summary(app);
            if (summary.isEmpty() || summary.get().requests() == 0) {
                notChecked.add("http: no requests recorded apart from Actuator's");
                return;
            }
            HttpStats.Summary s = summary.get();
            readings.put("httpRequests", s.requests() + " requests, average " + ms(s.averageMs())
                    + ", slowest recent " + ms(s.recentMaxMs()) + ", " + s.serverErrors() + " server errors (5xx), "
                    + s.clientErrors() + " client errors (4xx)");
            if (s.serverErrors() > 0) {
                double rate = (double) s.serverErrors() / s.requests();
                String worst = s.endpoints().stream()
                        .filter(e -> e.serverErrors() > 0)
                        .sorted(Comparator.comparingLong(HttpStats.EndpointStat::serverErrors).reversed())
                        .limit(3)
                        .map(e -> e.uri() + " (" + e.serverErrors() + ")")
                        .reduce((a, b) -> a + ", " + b).orElse("");
                Severity severity = rate >= ERROR_RATE_CRITICAL && s.requests() >= ERROR_RATE_MIN_REQUESTS
                        ? Severity.CRITICAL : Severity.WARNING;
                add(severity, "http", s.serverErrors() + " of " + s.requests() + " requests (" + pct1(rate)
                        + ") failed with a server error. Most from: " + worst + ".",
                        "http.server.requests{outcome=SERVER_ERROR}", "Search the application's log for the "
                                + "exceptions; set_log_level can raise a logger to DEBUG.");
            }
            List<HttpStats.EndpointStat> byAverage = s.endpoints().stream()
                    .filter(e -> e.requests() > 0)
                    .sorted(Comparator.comparingDouble(HttpStats.EndpointStat::averageMs).reversed())
                    .toList();
            slowest = byAverage.subList(0, Math.min(5, byAverage.size()));
            int reported = 0;
            for (HttpStats.EndpointStat e : byAverage) {
                if (reported == 3) {
                    break;
                }
                if (e.averageMs() >= SLOW_AVERAGE_MS) {
                    add(Severity.WARNING, "http", e.uri() + " is slow: " + ms(e.averageMs()) + " on average over "
                            + e.requests() + " requests.", "average " + ms(e.averageMs()) + ", slowest recent "
                                    + ms(e.recentMaxMs()), "Call get_thread_dump while it runs to see where it waits.");
                    reported++;
                } else if (e.recentMaxMs() >= SLOW_MAX_MS) {
                    add(Severity.WARNING, "http", "A recent request to " + e.uri() + " took " + ms(e.recentMaxMs())
                            + ", although the average is " + ms(e.averageMs()) + ".", "slowest recent "
                                    + ms(e.recentMaxMs()), "Look for timeouts or lock waits on some calls.");
                    reported++;
                }
            }
            if (s.truncated()) {
                notChecked.add("http: only the first " + HttpStats.MAX_URIS + " URIs were read");
            }
        }
    }

    static String pct(double ratio) {
        return String.format(Locale.ROOT, "%.0f%%", ratio * 100);
    }

    /** One decimal, so 4.98% is not shown as 5% next to a 5% threshold. */
    static String pct1(double ratio) {
        return String.format(Locale.ROOT, "%.1f%%", ratio * 100);
    }

    static String mb(double bytes) {
        return String.format(Locale.ROOT, "%,.0f MB", bytes / (1024 * 1024));
    }

    static String ms(double millis) {
        return millis >= 1000 ? String.format(Locale.ROOT, "%.2f s", millis / 1000)
                : String.format(Locale.ROOT, "%.0f ms", millis);
    }

    static String seconds(double s) {
        return String.format(Locale.ROOT, "%.1f s", s);
    }

    static String duration(double seconds) {
        long s = (long) seconds;
        if (s < 60) {
            return s + " s";
        }
        if (s < 3600) {
            return s / 60 + " min";
        }
        if (s < 86400) {
            return String.format(Locale.ROOT, "%d h %d min", s / 3600, (s % 3600) / 60);
        }
        return String.format(Locale.ROOT, "%d d %d h", s / 86400, (s % 86400) / 3600);
    }
}
