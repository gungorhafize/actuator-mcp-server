package dev.actuatormcp.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.ServerSocket;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import dev.actuatormcp.FakeActuator;

class ActuatorClientTest {

    private final FakeActuator actuator = new FakeActuator();

    @AfterEach
    void stop() {
        actuator.close();
    }

    @Test
    void readsAnEndpoint() {
        actuator.json("health", FakeActuator.fixture("health-up.json"));

        assertThat(actuator.client().get("shop", "health").path("status").asString()).isEqualTo("UP");
    }

    @Test
    void sendsBasicAuthAndNeverShowsThePassword() {
        ActuatorClient client = actuator.client(new ActuatorProperties.App(actuator.url(), "ops", "s3cret", null));
        actuator.answer("health", 401, FakeActuator.JSON, "");

        assertThatThrownBy(() -> client.get("shop", "health"))
                .isInstanceOf(ActuatorException.class)
                .hasMessageContaining("HTTP 401")
                .hasMessageContaining("ACTUATOR_USERNAME")
                .hasMessageNotContaining("s3cret");
        String expected = "Basic " + Base64.getEncoder().encodeToString("ops:s3cret".getBytes());
        assertThat(actuator.requests.get(0).authorization()).isEqualTo(expected);
    }

    @Test
    void prefersABearerToken() {
        actuator.json("health", "{\"status\":\"UP\"}");
        ActuatorClient client = actuator.client(new ActuatorProperties.App(actuator.url(), "ops", "pw", "tok-1"));

        client.get(null, "health");

        assertThat(actuator.requests.get(0).authorization()).isEqualTo("Bearer tok-1");
    }

    @Test
    void saysWhichEndpointToExposeOnA404() {
        assertThatThrownBy(() -> actuator.client().get("shop", "threaddump"))
                .isInstanceOf(ActuatorException.class)
                .hasMessageContaining("management.endpoints.web.exposure.include=threaddump");
    }

    @Test
    void aMissingMetricIsEmptyWhenOptional() {
        assertThat(actuator.client().find("shop", "metrics/nope")).isEmpty();
    }

    @Test
    void aWrongRootUrlGetsAUrlHint() {
        assertThatThrownBy(() -> actuator.client().root("shop"))
                .hasMessageContaining("usually ends in /actuator");
    }

    @Test
    void healthIsReadEvenWhenTheApplicationIsDown() {
        actuator.answer("health", 503, FakeActuator.JSON, FakeActuator.fixture("health-down.json"));

        assertThat(actuator.client().health("shop").path("status").asString()).isEqualTo("DOWN");
        assertThatThrownBy(() -> actuator.client().get("shop", "health")).hasMessageContaining("HTTP 503");
    }

    @Test
    void explainsALoginPage() {
        actuator.answer("metrics", 200, "text/html", "<html>Please sign in</html>");

        assertThatThrownBy(() -> actuator.client().get("shop", "metrics"))
                .hasMessageContaining("instead of JSON")
                .hasMessageContaining("login page");
    }

    @Test
    void explainsAnApplicationThatIsNotRunning() throws Exception {
        int freePort;
        try (ServerSocket s = new ServerSocket(0)) {
            freePort = s.getLocalPort();
        }
        ActuatorClient client = actuator.client(new ActuatorProperties.App(
                "http://user:pw@127.0.0.1:" + freePort + "/actuator", null, null, null));

        assertThatThrownBy(() -> client.get("shop", "health"))
                .isInstanceOf(ActuatorException.class)
                .hasMessageContaining("Is the application running?")
                .hasMessageContaining("http://127.0.0.1:" + freePort + "/actuator")
                .hasMessageNotContaining("user:pw");
    }

    @Test
    void choosesTheApplication() {
        Map<String, ActuatorProperties.App> apps = new LinkedHashMap<>();
        apps.put("orders", new ActuatorProperties.App("http://localhost:8081/actuator", null, null, null));
        apps.put("billing", new ActuatorProperties.App("http://localhost:8082/actuator", null, null, null));
        apps.put("unused", new ActuatorProperties.App(" ", null, null, null));
        ActuatorClient client = new ActuatorClient(RestClient.builder(), FakeActuator.properties(apps, false));

        assertThat(client.appNames()).containsExactly("billing", "orders");
        assertThat(client.resolve(" orders ")).isEqualTo("orders");
        assertThatThrownBy(() -> client.resolve(null)).hasMessageContaining("name one with `app`: billing, orders");
        assertThatThrownBy(() -> client.resolve("shop")).hasMessageContaining("No application named 'shop'");
    }

    @Test
    void anEmptyConfigurationSaysWhatToSet() {
        ActuatorClient client = new ActuatorClient(RestClient.builder(), FakeActuator.properties(Map.of(), false));

        assertThatThrownBy(() -> client.resolve(null)).hasMessageContaining("Set ACTUATOR_URL");
    }

    @Test
    void sendsUserInfoFromTheUrlAsBasicAuth() {
        actuator.json("health", "{\"status\":\"UP\"}");
        String url = actuator.url().replace("http://", "http://ops:s%3Acret@");
        ActuatorClient client = actuator.client(new ActuatorProperties.App(url, null, null, null));

        client.get("shop", "health");

        assertThat(client.displayUrl("shop")).isEqualTo(actuator.url());
        assertThat(actuator.requests.get(0).authorization())
                .isEqualTo("Basic " + Base64.getEncoder().encodeToString("ops:s:cret".getBytes()));
    }

    @Test
    void redactsUserInfo() {
        assertThat(ActuatorClient.redact("http://a:b@host:8080/actuator")).isEqualTo("http://host:8080/actuator");
        assertThat(ActuatorClient.redact("http://host/actuator")).isEqualTo("http://host/actuator");
    }

    @Test
    void encodesNamesAndValues() {
        assertThat(ActuatorClient.segment("a b/c")).isEqualTo("a%20b%2Fc");
        assertThat(ActuatorClient.param("uri:/api/orders/{id}")).isEqualTo("uri%3A%2Fapi%2Forders%2F%7Bid%7D");
    }
}
