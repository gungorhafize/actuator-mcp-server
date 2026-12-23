package dev.actuatormcp.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import dev.actuatormcp.FakeActuator;
import dev.actuatormcp.client.ActuatorClient;
import dev.actuatormcp.client.ActuatorException;
import dev.actuatormcp.client.ActuatorProperties;

class LoggerServiceTest {

    private final FakeActuator actuator = new FakeActuator();

    @AfterEach
    void stop() {
        actuator.close();
    }

    private LoggerService service(boolean allowChanges) {
        ActuatorProperties props = FakeActuator.properties(
                Map.of("shop", new ActuatorProperties.App(actuator.url(), null, null, null)), allowChanges);
        return new LoggerService(new ActuatorClient(RestClient.builder(), props), props);
    }

    @Test
    void withoutAFilterListsOnlyExplicitLevels() {
        actuator.json("loggers", FakeActuator.fixture("loggers.json"));

        LoggerService.LoggersView v = service(false).loggers(null, null);

        assertThat(v.loggers()).extracting(LoggerService.LoggerLevel::name)
                .containsExactly("ROOT", "com.example.shop", "org.springframework.web");
        assertThat(v.changesAllowed()).isFalse();
    }

    @Test
    void aFilterShowsInheritedLevelsToo() {
        actuator.json("loggers", FakeActuator.fixture("loggers.json"));

        LoggerService.LoggersView v = service(true).loggers(null, "SHOP");

        assertThat(v.loggers()).containsExactly(
                new LoggerService.LoggerLevel("com.example.shop", "DEBUG", "DEBUG"),
                new LoggerService.LoggerLevel("com.example.shop.ReportService", null, "DEBUG"));
    }

    @Test
    void changingALevelIsOffByDefaultAndSendsNothing() {
        assertThatThrownBy(() -> service(false).setLevel(null, "com.example", "DEBUG"))
                .isInstanceOf(ActuatorException.class)
                .hasMessageContaining("ACTUATOR_ALLOW_LOG_CHANGES=true");
        assertThat(actuator.requests).isEmpty();
    }

    @Test
    void changesALevelAndReportsBeforeAndAfter() {
        actuator.json("loggers/com.example", "{\"effectiveLevel\":\"INFO\"}");

        LoggerService.LevelChange c = service(true).setLevel(null, " com.example ", "debug");

        assertThat(actuator.requests).extracting(FakeActuator.Request::method).containsExactly("GET", "POST", "GET");
        assertThat(actuator.requests.get(1).body()).isEqualTo("{\"configuredLevel\":\"DEBUG\"}");
        assertThat(c.before().effectiveLevel()).isEqualTo("INFO");
        assertThat(c.logger()).isEqualTo("com.example");
    }

    @Test
    void resetSendsANullLevel() {
        actuator.json("loggers/ROOT", "{\"configuredLevel\":\"WARN\",\"effectiveLevel\":\"WARN\"}");

        service(true).setLevel("shop", "ROOT", "reset");

        assertThat(actuator.requests.get(1).body()).isEqualTo("{\"configuredLevel\":null}");
    }

    @Test
    void rejectsBadNamesAndLevelsBeforeCallingTheApplication() {
        LoggerService s = service(true);

        assertThatThrownBy(() -> s.setLevel(null, "../env", "DEBUG")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> s.setLevel(null, "com.example", "LOUD")).hasMessageContaining("not one of");
        assertThat(actuator.requests).isEmpty();
    }
}
