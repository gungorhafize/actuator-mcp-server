package dev.actuatormcp.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import dev.actuatormcp.FakeActuator;

class HttpStatsTest {

    private final FakeActuator actuator = new FakeActuator();
    private final HttpStats stats = new HttpStats(new Metrics(actuator.client()));

    @AfterEach
    void stop() {
        actuator.close();
    }

    /** Two application URIs and one Actuator URI, like the demo shop. */
    static void shop(FakeActuator a) {
        a.json("metrics/http.server.requests", "{\"name\":\"http.server.requests\",\"baseUnit\":\"seconds\","
                + "\"measurements\":[{\"statistic\":\"COUNT\",\"value\":500}],\"availableTags\":[{\"tag\":\"uri\","
                + "\"values\":[\"/api/payments\",\"/actuator/metrics\",\"/api/reports/daily\"]},"
                + "{\"tag\":\"outcome\",\"values\":[\"SUCCESS\",\"SERVER_ERROR\",\"CLIENT_ERROR\"]}]}");
        a.json("metrics/http.server.requests?tag=uri%3A%2Fapi%2Fpayments", "{\"name\":\"http.server.requests\","
                + "\"measurements\":[{\"statistic\":\"COUNT\",\"value\":100},{\"statistic\":\"TOTAL_TIME\","
                + "\"value\":2.0},{\"statistic\":\"MAX\",\"value\":0.05}],\"availableTags\":[{\"tag\":\"outcome\","
                + "\"values\":[\"SUCCESS\",\"SERVER_ERROR\"]}]}");
        a.metric("http.server.requests?tag=uri%3A%2Fapi%2Fpayments&tag=outcome%3ASERVER_ERROR", "COUNT", 25);
        a.json("metrics/http.server.requests?tag=uri%3A%2Fapi%2Freports%2Fdaily", "{\"name\":"
                + "\"http.server.requests\",\"measurements\":[{\"statistic\":\"COUNT\",\"value\":10},"
                + "{\"statistic\":\"TOTAL_TIME\",\"value\":23.5},{\"statistic\":\"MAX\",\"value\":3.2}],"
                + "\"availableTags\":[{\"tag\":\"outcome\",\"values\":[\"SUCCESS\"]}]}");
    }

    @Test
    void summarizesEachEndpointAndLeavesActuatorOut() {
        shop(actuator);

        HttpStats.Summary s = stats.summary("shop").orElseThrow();

        assertThat(s.endpoints()).extracting(HttpStats.EndpointStat::uri)
                .containsExactly("/api/reports/daily", "/api/payments");   // most total time first
        HttpStats.EndpointStat reports = s.endpoints().get(0);
        assertThat(reports.averageMs()).isEqualTo(2350.0);
        assertThat(reports.recentMaxMs()).isEqualTo(3200.0);
        HttpStats.EndpointStat payments = s.endpoints().get(1);
        assertThat(payments.serverErrors()).isEqualTo(25);
        assertThat(payments.averageMs()).isEqualTo(20.0);
        assertThat(s.requests()).isEqualTo(110);
        assertThat(s.serverErrors()).isEqualTo(25);
        assertThat(s.averageMs()).isEqualTo(231.8);
        assertThat(actuator.requests).noneMatch(r -> r.path().contains("actuator%2Fmetrics"));
    }

    @Test
    void isEmptyWithoutRequests() {
        assertThat(stats.summary("shop")).isEmpty();
    }
}
