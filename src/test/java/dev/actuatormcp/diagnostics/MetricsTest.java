package dev.actuatormcp.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import dev.actuatormcp.FakeActuator;
import dev.actuatormcp.client.ActuatorException;

class MetricsTest {

    private final FakeActuator actuator = new FakeActuator();
    private final Metrics metrics = new Metrics(actuator.client());

    @AfterEach
    void stop() {
        actuator.close();
    }

    @Test
    void readsStatisticsUnitAndTags() {
        actuator.json("metrics/http.server.requests", "{\"name\":\"http.server.requests\",\"baseUnit\":\"seconds\","
                + "\"measurements\":[{\"statistic\":\"COUNT\",\"value\":292.0},{\"statistic\":\"TOTAL_TIME\","
                + "\"value\":77.8},{\"statistic\":\"MAX\",\"value\":3.5}],\"availableTags\":[{\"tag\":\"uri\","
                + "\"values\":[\"/api/orders\",\"/actuator\"]}]}");

        Metrics.Sample s = metrics.read("shop", "http.server.requests").orElseThrow();

        assertThat(s.baseUnit()).isEqualTo("seconds");
        assertThat(s.stat("COUNT")).contains(292.0);
        assertThat(s.stat("MAX")).contains(3.5);
        assertThat(s.availableTags().get("uri")).containsExactly("/api/orders", "/actuator");
    }

    @Test
    void sendsEachTagAsAnEncodedParameter() {
        actuator.metric("http.server.requests?tag=uri%3A%2Fapi%2Forders%2F%7Bid%7D&tag=outcome%3ASERVER_ERROR",
                "COUNT", 4);

        assertThat(metrics.read("shop", "http.server.requests", "uri:/api/orders/{id}", "outcome:SERVER_ERROR")
                .flatMap(s -> s.stat("COUNT"))).contains(4.0);
    }

    @Test
    void rejectsNamesAndTagsThatCouldChangeTheUrl() {
        assertThatThrownBy(() -> metrics.read("shop", "../env")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> metrics.read("shop", "jvm.memory.used", "area"))
                .hasMessageContaining("key:value");
        assertThat(actuator.requests).isEmpty();
    }

    @Test
    void suggestsCloseNamesForATypo() {
        actuator.json("metrics", FakeActuator.fixture("metrics-names.json"));

        assertThatThrownBy(() -> metrics.require("shop", "jvm.memory.usedd"))
                .isInstanceOf(ActuatorException.class)
                .hasMessageContaining("Similar names: jvm.memory.used, jvm.memory.max.");
        assertThatThrownBy(() -> metrics.require("shop", "completely.different.thing"))
                .hasMessageContaining("Call list_metrics");
    }

    @Test
    void listsNamesSorted() {
        actuator.json("metrics", "{\"names\":[\"b.two\",\"a.one\"]}");

        assertThat(metrics.names("shop")).containsExactly("a.one", "b.two");
    }

    @Test
    void measuresEditDistance() {
        assertThat(Metrics.distance("kitten", "sitting")).isEqualTo(3);
        assertThat(Metrics.distance("same", "same")).isZero();
    }
}
