package dev.actuatormcp.diagnostics;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import dev.actuatormcp.client.ActuatorClient;
import tools.jackson.databind.JsonNode;

/** Reads the {@code health} endpoint and flattens its tree of indicators. */
@org.springframework.stereotype.Component
public class HealthService {

    static final String HIDDEN_HINT = "The application shows only its overall status. To see which part is "
            + "failing, set management.endpoint.health.show-details=always (or when-authorized) in it.";

    private final ActuatorClient client;

    public HealthService(ActuatorClient client) {
        this.client = client;
    }

    public HealthReport health(String app) {
        String name = client.resolve(app);
        return report(name, client.health(name));
    }

    static HealthReport report(String app, JsonNode root) {
        List<HealthReport.Component> components = new ArrayList<>();
        flatten("", root.path("components"), components);
        List<String> problems = components.stream()
                .filter(c -> !"UP".equals(c.status()))
                .map(HealthReport.Component::name)
                .toList();
        String status = root.path("status").asString("UNKNOWN");
        return new HealthReport(app, status, components, problems, components.isEmpty() ? HIDDEN_HINT : null);
    }

    private static void flatten(String prefix, JsonNode components, List<HealthReport.Component> out) {
        for (Map.Entry<String, JsonNode> e : components.properties()) {
            String name = prefix + e.getKey();
            JsonNode node = e.getValue();
            Map<String, Object> details = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> d : node.path("details").properties()) {
                details.put(d.getKey(), PlainJson.plain(d.getValue()));
            }
            out.add(new HealthReport.Component(name, node.path("status").asString("UNKNOWN"), details));
            if (node.has("components")) {
                flatten(name + "/", node.path("components"), out);
            }
        }
    }
}
