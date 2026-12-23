package dev.actuatormcp.diagnostics;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import dev.actuatormcp.client.ActuatorClient;
import dev.actuatormcp.client.ActuatorException;
import tools.jackson.databind.JsonNode;

/** Reads Micrometer metrics through the {@code metrics} endpoint. */
@Component
public class Metrics {

    private static final Pattern METRIC_NAME = Pattern.compile("[A-Za-z0-9_.\\-]{1,128}");
    private static final Pattern TAG = Pattern.compile("[^:]{1,128}:.{1,512}");

    private final ActuatorClient client;

    public Metrics(ActuatorClient client) {
        this.client = client;
    }

    /**
     * One metric, summed over every meter that matches the tags.
     *
     * @param statistics  statistic (VALUE, COUNT, TOTAL_TIME, MAX, ...) to value
     * @param availableTags tag name to the values that narrow the metric further
     */
    public record Sample(String name, String description, String baseUnit, Map<String, Double> statistics,
            Map<String, List<String>> availableTags) {

        public Optional<Double> stat(String statistic) {
            return Optional.ofNullable(statistics.get(statistic));
        }
    }

    /** Names of all metrics the application publishes, sorted. */
    public List<String> names(String app) {
        JsonNode names = client.get(app, "metrics").path("names");
        TreeSet<String> sorted = new TreeSet<>();
        for (JsonNode n : names) {
            sorted.add(n.asString(""));
        }
        return new ArrayList<>(sorted);
    }

    /**
     * Reads a metric. Empty when the application has no meter by that name with those tags.
     *
     * @param tags each as {@code key:value}, e.g. {@code area:heap}
     */
    public Optional<Sample> read(String app, String name, String... tags) {
        if (name == null || !METRIC_NAME.matcher(name.trim()).matches()) {
            throw new IllegalArgumentException("'" + name + "' is not a metric name, e.g. jvm.memory.used.");
        }
        StringBuilder path = new StringBuilder("metrics/").append(ActuatorClient.segment(name.trim()));
        char sep = '?';
        for (String tag : tags) {
            if (tag == null || !TAG.matcher(tag).matches()) {
                throw new IllegalArgumentException("Tag '" + tag + "' must look like key:value, e.g. area:heap.");
            }
            path.append(sep).append("tag=").append(ActuatorClient.param(tag));
            sep = '&';
        }
        return client.find(app, path.toString()).map(Metrics::sample);
    }

    /** Like {@link #read}, but a missing metric is an error that suggests similar names. */
    public Sample require(String app, String name, String... tags) {
        return read(app, name, tags).orElseThrow(() -> {
            if (tags.length > 0) {
                return new ActuatorException("Metric " + name + " has no data for tags " + String.join(", ", tags)
                        + ". Call get_metric without tags to see the available tag values.");
            }
            List<String> similar = similar(app, name);
            return new ActuatorException("The application has no metric named " + name + "."
                    + (similar.isEmpty() ? " Call list_metrics to see the names."
                            : " Similar names: " + String.join(", ", similar) + "."));
        });
    }

    /** Up to five names closest to {@code name} by edit distance, if any is reasonably close. */
    private List<String> similar(String app, String name) {
        String wanted = name.toLowerCase();
        int limit = Math.max(3, wanted.length() / 3);
        return names(app).stream()
                .map(n -> Map.entry(n, distance(wanted, n.toLowerCase())))
                .filter(e -> e.getValue() <= limit)
                .sorted(Map.Entry.<String, Integer>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
                .limit(5)
                .map(Map.Entry::getKey)
                .toList();
    }

    /** Levenshtein distance. */
    static int distance(String a, String b) {
        int[] previous = new int[b.length() + 1];
        int[] current = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                current[j] = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1), previous[j - 1] + cost);
            }
            int[] t = previous;
            previous = current;
            current = t;
        }
        return previous[b.length()];
    }

    static Sample sample(JsonNode node) {
        Map<String, Double> stats = new LinkedHashMap<>();
        for (JsonNode m : node.path("measurements")) {
            stats.put(m.path("statistic").asString(""), m.path("value").asDouble());
        }
        Map<String, List<String>> tags = new LinkedHashMap<>();
        for (JsonNode t : node.path("availableTags")) {
            List<String> values = new ArrayList<>();
            for (JsonNode v : t.path("values")) {
                values.add(v.asString(""));
            }
            tags.put(t.path("tag").asString(""), values);
        }
        String unit = node.path("baseUnit").isString() ? node.path("baseUnit").asString() : null;
        String description = node.path("description").isString() ? node.path("description").asString() : null;
        return new Sample(node.path("name").asString(""), description, unit, stats, tags);
    }
}
