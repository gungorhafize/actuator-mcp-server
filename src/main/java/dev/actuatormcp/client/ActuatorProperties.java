package dev.actuatormcp.client;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The applications this server can inspect, by name, and how to reach them.
 *
 * @param apps                  name to Actuator base URL and credentials; entries without a URL are ignored, but
 *                              when none has one, {@code app} is the application on localhost:8080
 * @param allowLogLevelChanges  whether set_log_level may change a running application
 */
@ConfigurationProperties("actuator")
public record ActuatorProperties(
        Map<String, App> apps,
        @DefaultValue("3s") Duration connectTimeout,
        @DefaultValue("15s") Duration readTimeout,
        @DefaultValue("false") boolean allowLogLevelChanges) {

    static final String DEFAULT_APP = "app";
    static final String DEFAULT_URL = "http://localhost:8080/actuator";

    public ActuatorProperties {
        apps = apps == null ? Map.of() : withDefaultUrl(apps);
    }

    /** The default must not show up next to applications the user named: it would look like one that is down. */
    private static Map<String, App> withDefaultUrl(Map<String, App> apps) {
        App app = apps.get(DEFAULT_APP);
        if (app == null || apps.values().stream().anyMatch(App::hasUrl)) {
            return Map.copyOf(apps);
        }
        Map<String, App> out = new HashMap<>(apps);
        out.put(DEFAULT_APP, new App(DEFAULT_URL, app.username(), app.password(), app.token()));
        return Map.copyOf(out);
    }

    /**
     * @param url      the Actuator base URL, e.g. http://localhost:8080/actuator
     * @param username HTTP Basic user, if the endpoints are secured that way
     * @param password HTTP Basic password
     * @param token    bearer token, if the endpoints are secured that way
     */
    public record App(String url, String username, String password, String token) {

        public boolean hasUrl() {
            return url != null && !url.isBlank();
        }

        boolean hasBasicAuth() {
            return username != null && !username.isBlank();
        }

        boolean hasToken() {
            return token != null && !token.isBlank();
        }
    }
}
