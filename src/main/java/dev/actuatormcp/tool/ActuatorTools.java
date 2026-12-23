package dev.actuatormcp.tool;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpTool.McpAnnotations;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import dev.actuatormcp.client.ActuatorClient;
import dev.actuatormcp.client.ActuatorException;
import dev.actuatormcp.diagnostics.EnvironmentService;
import dev.actuatormcp.diagnostics.HealthReport;
import dev.actuatormcp.diagnostics.HealthService;
import dev.actuatormcp.diagnostics.HttpStats;
import dev.actuatormcp.diagnostics.LoggerService;
import dev.actuatormcp.diagnostics.Metrics;
import dev.actuatormcp.diagnostics.PerformanceDiagnosis;
import dev.actuatormcp.diagnostics.ThreadDumpAnalyzer;
import tools.jackson.databind.JsonNode;

/** The MCP tools. Each one is a thin layer over a service in {@code dev.actuatormcp.diagnostics}. */
@Component
public class ActuatorTools {

    static final String APP_HELP = "Application name from list_apps. Can be left out when only one is configured.";

    private final ActuatorClient client;
    private final HealthService health;
    private final Metrics metrics;
    private final HttpStats http;
    private final PerformanceDiagnosis diagnosis;
    private final ThreadDumpAnalyzer threads;
    private final EnvironmentService environment;
    private final LoggerService loggers;

    public ActuatorTools(ActuatorClient client, HealthService health, Metrics metrics, HttpStats http,
            PerformanceDiagnosis diagnosis, ThreadDumpAnalyzer threads, EnvironmentService environment,
            LoggerService loggers) {
        this.client = client;
        this.health = health;
        this.metrics = metrics;
        this.http = http;
        this.diagnosis = diagnosis;
        this.threads = threads;
        this.environment = environment;
        this.loggers = loggers;
    }

    /**
     * @param endpoints the Actuator endpoints the application exposes, e.g. health, metrics, loggers
     * @param error     why the application could not be reached, when it could not
     */
    public record AppView(String name, String url, boolean reachable, List<String> endpoints, String error) {
    }

    public record MetricList(String app, String filter, int count, List<String> names) {
    }

    @McpTool(name = "list_apps",
            description = "The Spring Boot applications this server can inspect, whether each one answers, "
                    + "and which Actuator endpoints it exposes. Call it first when unsure which app to use.",
            annotations = @McpAnnotations(title = "List applications", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = true))
    public List<AppView> listApps() {
        List<AppView> out = new ArrayList<>();
        for (String name : client.appNames()) {
            try {
                JsonNode links = client.root(name).path("_links");
                List<String> endpoints = new ArrayList<>();
                for (Map.Entry<String, JsonNode> e : links.properties()) {
                    String key = e.getKey();
                    if (!"self".equals(key) && !e.getValue().path("templated").asBoolean(false)) {
                        endpoints.add(key);
                    }
                }
                out.add(new AppView(name, client.displayUrl(name), true, endpoints, null));
            } catch (ActuatorException e) {
                out.add(new AppView(name, client.displayUrl(name), false, List.of(), e.getMessage()));
            }
        }
        return out;
    }

    @McpTool(name = "diagnose_performance",
            description = "Checks a running application in one pass and explains what is wrong: health, heap "
                    + "and garbage collection, CPU, blocked threads, database connection pool, HTTP error rate "
                    + "and slow endpoints. Use it first for questions like 'why is my app slow?' or 'is "
                    + "anything wrong?'. Returns findings (most serious first), the readings behind them, the "
                    + "slowest endpoints and what could not be checked.",
            annotations = @McpAnnotations(title = "Diagnose performance", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = true))
    public PerformanceDiagnosis.Report diagnosePerformance(
            @McpToolParam(description = APP_HELP, required = false) String app) {
        return diagnosis.diagnose(app);
    }

    @McpTool(name = "get_health",
            description = "The application's health: overall status (UP, DOWN, OUT_OF_SERVICE) and each "
                    + "indicator such as db, diskSpace or redis with its details.",
            annotations = @McpAnnotations(title = "Health", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = true))
    public HealthReport getHealth(@McpToolParam(description = APP_HELP, required = false) String app) {
        return health.health(app);
    }

    @McpTool(name = "list_metrics",
            description = "Names of the Micrometer metrics the application publishes, e.g. jvm.memory.used or "
                    + "http.server.requests. Use a filter such as 'jvm' or 'hikari' to narrow the list.",
            annotations = @McpAnnotations(title = "List metrics", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = true))
    public MetricList listMetrics(
            @McpToolParam(description = "Part of the name, e.g. jvm, http, hikari, cache.", required = false)
            String filter,
            @McpToolParam(description = APP_HELP, required = false) String app) {
        String name = client.resolve(app);
        String f = filter == null ? "" : filter.trim().toLowerCase(Locale.ROOT);
        List<String> names = metrics.names(name).stream().filter(n -> n.toLowerCase(Locale.ROOT).contains(f))
                .toList();
        return new MetricList(name, f.isEmpty() ? null : f, names.size(), names);
    }

    @McpTool(name = "get_metric",
            description = "One metric's current values (VALUE, COUNT, TOTAL_TIME, MAX ...) in its base unit, "
                    + "summed over all its meters, plus the tags that can narrow it. Narrow with tags like "
                    + "area:heap, uri:/api/orders or outcome:SERVER_ERROR. Times are in seconds.",
            annotations = @McpAnnotations(title = "Metric", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = true))
    public Metrics.Sample getMetric(
            @McpToolParam(description = "Metric name, e.g. jvm.memory.used.") String name,
            @McpToolParam(description = "Tags as key:value, e.g. [\"area:heap\"].", required = false)
            List<String> tags,
            @McpToolParam(description = APP_HELP, required = false) String app) {
        String resolved = client.resolve(app);
        String[] t = tags == null ? new String[0] : tags.toArray(String[]::new);
        return metrics.require(resolved, name, t);
    }

    @McpTool(name = "get_http_stats",
            description = "Statistics per HTTP endpoint since the application started: requests, server "
                    + "errors (5xx), client errors (4xx), average and recent maximum time in milliseconds. "
                    + "Sorted by total time spent, so the endpoints that cost the most come first. Actuator's "
                    + "own endpoints are left out.",
            annotations = @McpAnnotations(title = "HTTP endpoint statistics", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = true))
    public HttpStats.Summary getHttpStats(@McpToolParam(description = APP_HELP, required = false) String app) {
        String name = client.resolve(app);
        return http.summary(name).orElseThrow(() -> new ActuatorException(name + " has recorded no HTTP "
                + "requests yet, or it is not a web application."));
    }

    @McpTool(name = "get_thread_dump",
            description = "A summary of the application's threads right now: how many in each state, "
                    + "deadlocks, threads BLOCKED on a lock and who holds it, and where threads are inside the "
                    + "application's own code. Use it while something is slow or stuck.",
            annotations = @McpAnnotations(title = "Thread dump summary", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = false, openWorldHint = true))
    public ThreadDumpAnalyzer.Summary getThreadDump(
            @McpToolParam(description = APP_HELP, required = false) String app) {
        return threads.summarize(app);
    }

    @McpTool(name = "get_environment",
            description = "Active profiles and configuration properties, each with the source it came from "
                    + "(application.yml, environment variable ...). Secrets are always masked. Use a filter "
                    + "such as 'datasource' or 'server.port'.",
            annotations = @McpAnnotations(title = "Configuration", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = true))
    public EnvironmentService.EnvironmentView getEnvironment(
            @McpToolParam(description = "Part of the property name, e.g. datasource.", required = false)
            String filter,
            @McpToolParam(description = APP_HELP, required = false) String app) {
        return environment.environment(app, filter);
    }

    @McpTool(name = "get_loggers",
            description = "Log levels. Without a filter, only the loggers with a level set explicitly; with "
                    + "a filter such as 'com.example', every matching logger with its effective level.",
            annotations = @McpAnnotations(title = "Log levels", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = true))
    public LoggerService.LoggersView getLoggers(
            @McpToolParam(description = "Part of the logger name, e.g. com.example.", required = false)
            String filter,
            @McpToolParam(description = APP_HELP, required = false) String app) {
        return loggers.loggers(app, filter);
    }

    @McpTool(name = "set_log_level",
            description = "Changes a logger's level in the running application, e.g. com.example.orders to "
                    + "DEBUG while investigating; RESET goes back to the inherited level. The change is lost "
                    + "when the application restarts. Off unless this server was started with "
                    + "ACTUATOR_ALLOW_LOG_CHANGES=true. Ask the user before calling it.",
            annotations = @McpAnnotations(title = "Set log level", readOnlyHint = false,
                    destructiveHint = false, idempotentHint = true, openWorldHint = true))
    public LoggerService.LevelChange setLogLevel(
            @McpToolParam(description = "Logger name, e.g. com.example.orders or ROOT.") String logger,
            @McpToolParam(description = "TRACE, DEBUG, INFO, WARN, ERROR, OFF or RESET.") String level,
            @McpToolParam(description = APP_HELP, required = false) String app) {
        return loggers.setLevel(app, logger, level);
    }
}
