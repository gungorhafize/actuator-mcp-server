package dev.actuatormcp.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import dev.actuatormcp.FakeActuator;
import dev.actuatormcp.client.ActuatorClient;
import dev.actuatormcp.client.ActuatorException;
import dev.actuatormcp.diagnostics.Finding.Severity;

class PerformanceDiagnosisTest {

    private static final double MB = 1024 * 1024;

    private final FakeActuator actuator = new FakeActuator();

    @AfterEach
    void stop() {
        actuator.close();
    }

    private PerformanceDiagnosis diagnosis() {
        ActuatorClient client = actuator.client();
        Metrics metrics = new Metrics(client);
        return new PerformanceDiagnosis(client, new HealthService(client), metrics, new HttpStats(metrics));
    }

    private void names(String... names) {
        actuator.json("metrics", "{\"names\":[\"" + String.join("\",\"", names) + "\"]}");
    }

    @Test
    void aHealthyApplicationHasNoProblems() {
        actuator.json("health", FakeActuator.fixture("health-up.json"));
        names("process.uptime", "jvm.memory.used", "jvm.memory.max", "jvm.gc.pause", "process.cpu.usage",
                "jvm.threads.live", "jvm.threads.states");
        actuator.metric("process.uptime", "VALUE", 7200);
        actuator.metric("jvm.memory.used?tag=area%3Aheap", "VALUE", 300 * MB);
        actuator.metric("jvm.memory.max?tag=area%3Aheap", "VALUE", 1024 * MB);
        actuator.metric("jvm.gc.pause", "COUNT", 40, "TOTAL_TIME", 1.2, "MAX", 0.02);
        actuator.metric("process.cpu.usage", "VALUE", 0.12);
        actuator.metric("jvm.threads.live", "VALUE", 31);
        actuator.metric("jvm.threads.states?tag=state%3Ablocked", "VALUE", 0);

        PerformanceDiagnosis.Report r = diagnosis().diagnose(null);

        assertThat(r.app()).isEqualTo("shop");
        assertThat(r.verdict()).isEqualTo("No problems found in the signals that were checked.");
        assertThat(r.findings()).isEmpty();
        assertThat(r.readings()).containsEntry("health", "UP")
                .containsEntry("uptime", "2 h 0 min")
                .containsEntry("heap", "300 MB used of 1,024 MB max (29%)")
                .containsEntry("gc", "40 pauses, 1.2 s in total (0% of uptime), longest recent 20 ms")
                .containsEntry("cpu", "process 12%")
                .containsEntry("threads", "31 live");
        assertThat(r.notChecked()).anyMatch(s -> s.startsWith("database:")).anyMatch(s -> s.startsWith("http:"));
    }

    @Test
    void findsEveryProblemAndPutsTheWorstFirst() {
        actuator.answer("health", 503, FakeActuator.JSON, FakeActuator.fixture("health-down.json"));
        names("process.uptime", "jvm.memory.used", "jvm.memory.max", "jvm.memory.usage.after.gc", "jvm.gc.pause",
                "process.cpu.usage", "system.cpu.usage", "jvm.threads.live", "jvm.threads.states",
                "hikaricp.connections.active", "hikaricp.connections.max", "hikaricp.connections.pending",
                "hikaricp.connections.timeout", "http.server.requests");
        actuator.metric("process.uptime", "VALUE", 3600);
        actuator.metric("jvm.memory.used?tag=area%3Aheap", "VALUE", 983 * MB);
        actuator.metric("jvm.memory.max?tag=area%3Aheap", "VALUE", 1024 * MB);
        actuator.metric("jvm.memory.usage.after.gc?tag=area%3Aheap", "VALUE", 0.9);
        actuator.metric("jvm.gc.pause", "COUNT", 5000, "TOTAL_TIME", 1000, "MAX", 1.5);
        actuator.metric("process.cpu.usage", "VALUE", 0.5);
        actuator.metric("system.cpu.usage", "VALUE", 0.6);
        actuator.metric("jvm.threads.live", "VALUE", 220);
        actuator.metric("jvm.threads.states?tag=state%3Ablocked", "VALUE", 3);
        actuator.metric("hikaricp.connections.active", "VALUE", 10);
        actuator.metric("hikaricp.connections.max", "VALUE", 10);
        actuator.metric("hikaricp.connections.pending", "VALUE", 4);
        actuator.metric("hikaricp.connections.timeout", "COUNT", 7);
        HttpStatsTest.shop(actuator);

        PerformanceDiagnosis.Report r = diagnosis().diagnose("shop");

        assertThat(r.findings()).extracting(Finding::severity).containsExactly(
                Severity.CRITICAL, Severity.CRITICAL, Severity.CRITICAL, Severity.CRITICAL, Severity.CRITICAL,
                Severity.WARNING, Severity.WARNING, Severity.WARNING, Severity.WARNING, Severity.WARNING);
        assertThat(r.verdict()).isEqualTo("5 critical, 5 warnings. Most serious: Health is DOWN: db, "
                + "redis/replica are not UP.");
        List<String> messages = r.findings().stream().map(Finding::message).toList();
        assertThat(messages).contains(
                "The heap is almost full (96%).",
                "The JVM spends 28% of its time in GC pauses.",
                "7 requests gave up waiting for a database connection.",
                "25 of 110 requests (22.7%) failed with a server error. Most from: /api/payments (25).",
                "3 threads are BLOCKED waiting for a lock.",
                "4 threads are waiting for a database connection.",
                "/api/reports/daily is slow: 2.35 s on average over 10 requests.");
        assertThat(r.slowestEndpoints()).extracting(HttpStats.EndpointStat::uri)
                .containsExactly("/api/reports/daily", "/api/payments");
        assertThat(r.readings().get("connectionPool")).isEqualTo("10 of 10 connections in use, 4 waiting, "
                + "7 timeouts");
    }

    @Test
    void aFewErrorsAreAWarningNotCritical() {
        assertThat(PerformanceDiagnosis.ERROR_RATE_MIN_REQUESTS).isEqualTo(20);
        actuator.json("health", "{\"status\":\"UP\"}");
        names("http.server.requests");
        actuator.json("metrics/http.server.requests", "{\"name\":\"http.server.requests\",\"measurements\":[],"
                + "\"availableTags\":[{\"tag\":\"uri\",\"values\":[\"/pay\"]}]}");
        actuator.json("metrics/http.server.requests?tag=uri%3A%2Fpay", "{\"name\":\"http.server.requests\","
                + "\"measurements\":[{\"statistic\":\"COUNT\",\"value\":5},{\"statistic\":\"TOTAL_TIME\","
                + "\"value\":0.1}],\"availableTags\":[{\"tag\":\"outcome\",\"values\":[\"SERVER_ERROR\"]}]}");
        actuator.metric("http.server.requests?tag=uri%3A%2Fpay&tag=outcome%3ASERVER_ERROR", "COUNT", 2);

        PerformanceDiagnosis.Report r = diagnosis().diagnose(null);

        assertThat(r.findings()).singleElement().satisfies(f -> {
            assertThat(f.severity()).isEqualTo(Severity.WARNING);
            assertThat(f.message()).startsWith("2 of 5 requests (40.0%)");
        });
        assertThat(r.readings()).containsEntry("health", "UP");
    }

    @Test
    void stillReportsHealthWhenMetricsAreNotExposed() {
        actuator.answer("health", 503, FakeActuator.JSON, "{\"status\":\"DOWN\"}");

        PerformanceDiagnosis.Report r = diagnosis().diagnose(null);

        assertThat(r.findings()).singleElement().satisfies(f -> {
            assertThat(f.message()).isEqualTo("Health is DOWN: details are hidden.");
            assertThat(f.next()).contains("show-details=always");
        });
        assertThat(r.notChecked()).singleElement().asString()
                .contains("management.endpoints.web.exposure.include=metrics");
    }

    @Test
    void anApplicationThatDoesNotAnswerIsAnError() throws Exception {
        ActuatorClient client;
        try (FakeActuator gone = new FakeActuator()) {
            client = gone.client();
        }
        Metrics metrics = new Metrics(client);
        PerformanceDiagnosis d = new PerformanceDiagnosis(client, new HealthService(client), metrics,
                new HttpStats(metrics));

        assertThatThrownBy(() -> d.diagnose(null))
                .isInstanceOf(ActuatorException.class)
                .hasMessageStartingWith("Nothing could be read from shop.")
                .hasMessageContaining("Is the application running?");
    }

    @Test
    void formatsNumbersForPeople() {
        assertThat(PerformanceDiagnosis.ms(950)).isEqualTo("950 ms");
        assertThat(PerformanceDiagnosis.ms(2349)).isEqualTo("2.35 s");
        assertThat(PerformanceDiagnosis.duration(45)).isEqualTo("45 s");
        assertThat(PerformanceDiagnosis.duration(3 * 86400 + 7200)).isEqualTo("3 d 2 h");
    }
}
