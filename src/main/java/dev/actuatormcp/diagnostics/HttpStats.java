package dev.actuatormcp.diagnostics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Component;

/**
 * Per-endpoint statistics from the {@code http.server.requests} metric. Actuator can only filter a metric by
 * tags, not group it, so each URI is read on its own. The {@code /actuator} URIs are left out: they include
 * this server's own calls.
 */
@Component
public class HttpStats {

    static final String METRIC = "http.server.requests";
    static final int MAX_URIS = 40;

    private final Metrics metrics;

    public HttpStats(Metrics metrics) {
        this.metrics = metrics;
    }

    /**
     * @param uri          the route template, e.g. /api/orders/{id}
     * @param requests     requests completed since the application started
     * @param serverErrors requests that ended with a 5xx status
     * @param clientErrors requests that ended with a 4xx status
     * @param averageMs    mean duration
     * @param recentMaxMs  the longest request in Micrometer's recent window (about two minutes)
     */
    public record EndpointStat(String uri, long requests, long serverErrors, long clientErrors, double averageMs,
            double recentMaxMs, double totalSeconds) {
    }

    /**
     * @param endpoints sorted by total time spent, the busiest first
     * @param truncated true when the application has more URIs than were read
     */
    public record Summary(long requests, long serverErrors, long clientErrors, double averageMs, double recentMaxMs,
            List<EndpointStat> endpoints, boolean truncated) {
    }

    /** Empty when the application has recorded no HTTP requests (or is not a web application). */
    public Optional<Summary> summary(String app) {
        Optional<Metrics.Sample> all = metrics.read(app, METRIC);
        if (all.isEmpty()) {
            return Optional.empty();
        }
        List<String> uris = all.get().availableTags().getOrDefault("uri", List.of()).stream()
                .filter(u -> !u.startsWith("/actuator"))
                .sorted()
                .toList();
        boolean truncated = uris.size() > MAX_URIS;
        List<EndpointStat> stats = new ArrayList<>();
        for (String uri : uris.subList(0, Math.min(uris.size(), MAX_URIS))) {
            metrics.read(app, METRIC, "uri:" + uri).ifPresent(s -> stats.add(stat(app, uri, s)));
        }
        stats.sort(Comparator.comparingDouble(EndpointStat::totalSeconds).reversed());

        long requests = 0;
        long serverErrors = 0;
        long clientErrors = 0;
        double total = 0;
        double max = 0;
        for (EndpointStat s : stats) {
            requests += s.requests();
            serverErrors += s.serverErrors();
            clientErrors += s.clientErrors();
            total += s.totalSeconds();
            max = Math.max(max, s.recentMaxMs());
        }
        double average = requests == 0 ? 0 : total * 1000 / requests;
        return Optional.of(new Summary(requests, serverErrors, clientErrors, round(average), round(max), stats,
                truncated));
    }

    private EndpointStat stat(String app, String uri, Metrics.Sample s) {
        long count = s.stat("COUNT").orElse(0.0).longValue();
        double total = s.stat("TOTAL_TIME").orElse(0.0);
        double max = s.stat("MAX").orElse(0.0);
        List<String> outcomes = s.availableTags().getOrDefault("outcome", List.of());
        long serverErrors = outcomes.contains("SERVER_ERROR") ? count(app, uri, "SERVER_ERROR") : 0;
        long clientErrors = outcomes.contains("CLIENT_ERROR") ? count(app, uri, "CLIENT_ERROR") : 0;
        double average = count == 0 ? 0 : total * 1000 / count;
        return new EndpointStat(uri, count, serverErrors, clientErrors, round(average), round(max * 1000),
                total);
    }

    private long count(String app, String uri, String outcome) {
        return metrics.read(app, METRIC, "uri:" + uri, "outcome:" + outcome)
                .flatMap(s -> s.stat("COUNT")).orElse(0.0).longValue();
    }

    static double round(double v) {
        return Math.round(v * 10) / 10.0;
    }
}
