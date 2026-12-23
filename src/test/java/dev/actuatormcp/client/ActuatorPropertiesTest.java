package dev.actuatormcp.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.client.RestClient;

/** Which applications the real application.yml configures. The machine's own environment is left out. */
class ActuatorPropertiesTest {

    private static ActuatorClient client(Map<String, Object> settings) throws IOException {
        MutablePropertySources sources = new MutablePropertySources();
        sources.addLast(new MapPropertySource("settings", settings));
        new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml"))
                .forEach(sources::addLast);
        Binder binder = new Binder(ConfigurationPropertySources.from(sources),
                new PropertySourcesPlaceholdersResolver(sources));
        return new ActuatorClient(RestClient.builder(), binder.bind("actuator", ActuatorProperties.class).get());
    }

    @Test
    void withoutSettingsTheLocalApplicationIsUsed() throws IOException {
        ActuatorClient client = client(Map.of());

        assertThat(client.appNames()).containsExactly("app");
        assertThat(client.displayUrl("app")).isEqualTo("http://localhost:8080/actuator");
    }

    @Test
    void namedApplicationsReplaceTheLocalDefault() throws IOException {
        ActuatorClient client = client(Map.of(
                "actuator.apps.orders.url", "http://localhost:8081/actuator",
                "actuator.apps.billing.url", "http://localhost:8082/actuator"));

        assertThat(client.appNames()).containsExactly("billing", "orders");
    }

    @Test
    void oneNamedApplicationNeedsNoAppArgument() throws IOException {
        ActuatorClient client = client(Map.of("actuator.apps.orders.url", "http://localhost:8081/actuator"));

        assertThat(client.resolve(null)).isEqualTo("orders");
    }

    @Test
    void actuatorUrlAddsAnApplicationToTheNamedOnes() throws IOException {
        ActuatorClient client = client(Map.of(
                "ACTUATOR_URL", "http://localhost:9090/actuator",
                "actuator.apps.orders.url", "http://localhost:8081/actuator"));

        assertThat(client.appNames()).containsExactly("app", "orders");
        assertThat(client.displayUrl("app")).isEqualTo("http://localhost:9090/actuator");
    }

    @Test
    void credentialsAloneApplyToTheLocalDefault() throws IOException {
        ActuatorProperties.App app = new ActuatorProperties(Map.of("app",
                new ActuatorProperties.App("", "user", "secret", "")), null, null, false).apps().get("app");

        assertThat(app).isEqualTo(new ActuatorProperties.App("http://localhost:8080/actuator", "user", "secret", ""));
    }
}
