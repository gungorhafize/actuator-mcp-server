package dev.actuatormcp.client;

import java.time.Duration;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The applications this server can inspect, by name, and how to reach them.
 *
 * @param apps                  name to Actuator base URL and credentials; entries without a URL are ignored
 * @param allowLogLevelChanges  whether set_log_level may change a running application
 */
@ConfigurationProperties("actuator")
public record ActuatorProperties(
        Map<String, App> apps,
        @DefaultValue("3s") Duration connectTimeout,
        @DefaultValue("15s") Duration readTimeout,
        @DefaultValue("false") boolean allowLogLevelChanges) {

    public ActuatorProperties {
        apps = apps == null ? Map.of() : Map.copyOf(apps);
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
