package dev.actuatormcp.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import dev.actuatormcp.FakeActuator;
import tools.jackson.databind.json.JsonMapper;

class HealthServiceTest {

    private static HealthReport report(String json) {
        return HealthService.report("shop", JsonMapper.builder().build().readTree(json));
    }

    @Test
    void flattensNestedIndicatorsAndListsProblems() {
        HealthReport r = report(FakeActuator.fixture("health-down.json"));

        assertThat(r.status()).isEqualTo("DOWN");
        assertThat(r.components()).extracting(HealthReport.Component::name)
                .containsExactly("db", "diskSpace", "redis", "redis/primary", "redis/replica", "ping");
        assertThat(r.problems()).containsExactly("db", "redis/replica");
        assertThat(r.components().get(0).details().get("error").toString())
                .contains("CannotGetJdbcConnectionException");
        assertThat(r.components().get(1).details()).containsEntry("free", 500L);
        assertThat(r.hint()).isNull();
    }

    @Test
    void explainsHiddenDetails() {
        HealthReport r = report("{\"status\":\"UP\"}");

        assertThat(r.components()).isEmpty();
        assertThat(r.hint()).contains("management.endpoint.health.show-details=always");
    }
}
