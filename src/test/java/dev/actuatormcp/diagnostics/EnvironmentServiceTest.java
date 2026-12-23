package dev.actuatormcp.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import dev.actuatormcp.FakeActuator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class EnvironmentServiceTest {

    private static final JsonNode ENV = JsonMapper.builder().build().readTree(FakeActuator.fixture("env.json"));

    private static Map<String, String> values(EnvironmentService.EnvironmentView v) {
        return v.properties().stream().collect(Collectors.toMap(EnvironmentService.Property::name,
                p -> String.valueOf(p.value())));
    }

    @Test
    void masksSecretsEvenWhenTheApplicationShowsThem() {
        EnvironmentService.EnvironmentView v = EnvironmentService.view("shop", ENV, null);

        Map<String, String> values = values(v);
        assertThat(values).containsEntry("spring.datasource.password", "******")
                .containsEntry("SPRING_DATASOURCE_PASSWORD", "******")
                .containsEntry("shop.payment.api-key", "******")
                .containsEntry("spring.datasource.url", "jdbc:postgresql://shop:******@db.internal:5432/shop")
                .containsEntry("spring.datasource.username", "shop")
                .containsEntry("JAVA_HOME", "/opt/java");
        assertThat(v.toString()).doesNotContain("s3cr3t", "plain-text-password", "pk_live_123", "from-env-secret");
        assertThat(v.activeProfiles()).containsExactly("prod");
        assertThat(v.note()).contains("Secrets are never shown");
    }

    @Test
    void keepsTheValueThatWins() {
        EnvironmentService.EnvironmentView v = EnvironmentService.view("shop", ENV, "server.port");

        assertThat(v.properties()).extracting(EnvironmentService.Property::name)
                .containsExactly("local.server.port", "server.port");   // 9090 in application.yml loses
        EnvironmentService.Property port = v.properties().get(1);
        assertThat(port.value()).isEqualTo("8080");
        assertThat(port.source()).contains("application-prod.yml");
        assertThat(v.matched()).isEqualTo(2);
        assertThat(v.note()).isNull();
    }

    @Test
    void filtersWithoutCaringAboutCase() {
        EnvironmentService.EnvironmentView v = EnvironmentService.view("shop", ENV, "DataSource");

        assertThat(v.properties()).extracting(EnvironmentService.Property::name).containsExactly(
                "SPRING_DATASOURCE_PASSWORD", "spring.datasource.url", "spring.datasource.username",
                "spring.datasource.password", "spring.datasource.hikari.maximum-pool-size");
        assertThat(v.filter()).isEqualTo("datasource");
    }
}
