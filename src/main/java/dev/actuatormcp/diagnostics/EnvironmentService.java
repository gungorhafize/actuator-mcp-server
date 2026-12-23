package dev.actuatormcp.diagnostics;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import dev.actuatormcp.client.ActuatorClient;
import tools.jackson.databind.JsonNode;

/**
 * Reads the {@code env} endpoint: active profiles and configuration properties. Values are masked again here,
 * whatever the application shows: a secret must not reach the LLM even when the application is configured with
 * management.endpoint.env.show-values=always.
 */
@Component
public class EnvironmentService {

    static final String MASK = "******";
    static final int MAX_PROPERTIES = 100;

    /** A key with one of these words holds a secret. */
    static final Pattern SENSITIVE_KEY = Pattern.compile(
            "(?i).*(password|passwd|pwd|secret|token|credential|private|api[._-]?key|access[._-]?key|"
                    + "auth|signature|cookie|session|jwt|bearer|salt|vcap_services|sun\\.java\\.command).*");

    /** user:password@ in a URL, e.g. a JDBC or Redis URL. */
    static final Pattern URL_CREDENTIALS = Pattern.compile("(?<=://)([^/@:\\s]+):([^/@\\s]+)@");

    private final ActuatorClient client;

    public EnvironmentService(ActuatorClient client) {
        this.client = client;
    }

    /**
     * @param properties the first value of each key in Spring's precedence order (which source wins)
     * @param truncated  true when more properties matched than were returned
     */
    public record EnvironmentView(String app, List<String> activeProfiles, String filter, int matched,
            List<Property> properties, boolean truncated, String note) {
    }

    /** @param source the property source the value came from, e.g. Config resource 'application.yml' */
    public record Property(String name, String value, String source) {
    }

    public EnvironmentView environment(String app, String filter) {
        String name = client.resolve(app);
        return view(name, client.get(name, "env"), filter);
    }

    static EnvironmentView view(String app, JsonNode root, String filter) {
        List<String> profiles = new ArrayList<>();
        for (JsonNode p : root.path("activeProfiles")) {
            profiles.add(p.asString(""));
        }
        String f = filter == null ? "" : filter.trim().toLowerCase(Locale.ROOT);
        List<Property> props = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int matched = 0;
        boolean anyHidden = false;
        for (JsonNode source : root.path("propertySources")) {
            String sourceName = source.path("name").asString("");
            for (Map.Entry<String, JsonNode> e : source.path("properties").properties()) {
                String key = e.getKey();
                if (!seen.add(key) || (!f.isEmpty() && !key.toLowerCase(Locale.ROOT).contains(f))) {
                    continue;
                }
                matched++;
                String value = mask(key, e.getValue().path("value"));
                anyHidden |= MASK.equals(value);
                if (props.size() < MAX_PROPERTIES) {
                    props.add(new Property(key, value, sourceName));
                }
            }
        }
        String note = anyHidden ? "Values shown as " + MASK + " are secrets, or the application hides values "
                + "(management.endpoint.env.show-values). Secrets are never shown." : null;
        return new EnvironmentView(app, profiles, f.isEmpty() ? null : f, matched, props,
                matched > props.size(), note);
    }

    static String mask(String key, JsonNode value) {
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        String text = value.isString() ? value.asString() : value.toString();
        if (SENSITIVE_KEY.matcher(key).matches()) {
            return MASK;
        }
        return URL_CREDENTIALS.matcher(text).replaceAll("$1:" + MASK + "@");
    }
}
