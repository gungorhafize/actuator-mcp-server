package dev.actuatormcp.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import dev.actuatormcp.FakeActuator;
import dev.actuatormcp.client.ActuatorClient;
import dev.actuatormcp.client.ActuatorProperties;
import dev.actuatormcp.diagnostics.EnvironmentService;
import dev.actuatormcp.diagnostics.HealthService;
import dev.actuatormcp.diagnostics.HttpStats;
import dev.actuatormcp.diagnostics.LoggerService;
import dev.actuatormcp.diagnostics.Metrics;
import dev.actuatormcp.diagnostics.PerformanceDiagnosis;
import dev.actuatormcp.diagnostics.ThreadDumpAnalyzer;

class ActuatorToolsTest {

    private final FakeActuator actuator = new FakeActuator();

    @AfterEach
    void stop() {
        actuator.close();
    }

    private ActuatorTools tools(Map<String, ActuatorProperties.App> apps) {
        ActuatorProperties props = FakeActuator.properties(apps, false);
        ActuatorClient client = new ActuatorClient(RestClient.builder(), props);
        Metrics metrics = new Metrics(client);
        HttpStats http = new HttpStats(metrics);
        HealthService health = new HealthService(client);
        return new ActuatorTools(client, health, metrics, http,
                new PerformanceDiagnosis(client, health, metrics, http), new ThreadDumpAnalyzer(client),
                new EnvironmentService(client), new LoggerService(client, props));
    }

    @Test
    void listsAppsWithTheirEndpointsAndSaysWhichDoNotAnswer() {
        actuator.json("", FakeActuator.fixture("root.json"));
        Map<String, ActuatorProperties.App> apps = new LinkedHashMap<>();
        apps.put("shop", new ActuatorProperties.App(actuator.url(), null, null, null));
        apps.put("gone", new ActuatorProperties.App("http://ops:pw@127.0.0.1:9/actuator", null, null, null));

        List<ActuatorTools.AppView> views = tools(apps).listApps();

        assertThat(views).extracting(ActuatorTools.AppView::name).containsExactly("gone", "shop");
        ActuatorTools.AppView gone = views.get(0);
        assertThat(gone.reachable()).isFalse();
        assertThat(gone.url()).isEqualTo("http://127.0.0.1:9/actuator");
        assertThat(gone.error()).contains("Is the application running?");
        ActuatorTools.AppView shop = views.get(1);
        assertThat(shop.reachable()).isTrue();
        assertThat(shop.endpoints()).containsExactly("env", "info", "loggers", "threaddump", "health", "metrics");
    }

    @Test
    void filtersMetricNames() {
        actuator.json("metrics", FakeActuator.fixture("metrics-names.json"));

        ActuatorTools.MetricList list = tools(Map.of("shop", new ActuatorProperties.App(actuator.url(), null,
                null, null))).listMetrics("HIKARI", null);

        assertThat(list.names()).isNotEmpty().allMatch(n -> n.startsWith("hikaricp."));
        assertThat(list.count()).isEqualTo(list.names().size());
    }

    @Test
    void explainsAnAppWithoutHttpTraffic() {
        ActuatorTools t = tools(Map.of("shop", new ActuatorProperties.App(actuator.url(), null, null, null)));

        assertThatThrownBy(() -> t.getHttpStats(null)).hasMessageContaining("has recorded no HTTP requests");
    }
}
