package dev.actuatormcp.diagnostics;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import dev.actuatormcp.client.ActuatorClient;
import dev.actuatormcp.client.ActuatorException;
import dev.actuatormcp.client.ActuatorProperties;
import tools.jackson.databind.JsonNode;

/**
 * Reads log levels and, only when the server was started with permission, changes them. Changing a level is
 * the one tool that writes to a running application, so it is off by default.
 */
@Component
public class LoggerService {

    static final Pattern LOGGER_NAME = Pattern.compile("[A-Za-z0-9_.$\\-]{1,200}");
    static final Set<String> LEVELS = Set.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL", "OFF");
    static final int MAX_LOGGERS = 100;

    private final ActuatorClient client;
    private final boolean allowChanges;

    public LoggerService(ActuatorClient client, ActuatorProperties props) {
        this.client = client;
        this.allowChanges = props.allowLogLevelChanges();
    }

    /** @param configuredLevel set explicitly for this logger; null when it inherits its parent's level */
    public record LoggerLevel(String name, String configuredLevel, String effectiveLevel) {
    }

    /**
     * @param loggers   without a filter, only the loggers with a level set explicitly; with one, every match
     * @param truncated true when more loggers matched than were returned
     */
    public record LoggersView(String app, String filter, int matched, List<LoggerLevel> loggers, boolean truncated,
            boolean changesAllowed) {
    }

    public record LevelChange(String app, String logger, LoggerLevel before, LoggerLevel after) {
    }

    public LoggersView loggers(String app, String filter) {
        String name = client.resolve(app);
        return view(name, client.get(name, "loggers"), filter, allowChanges);
    }

    static LoggersView view(String app, JsonNode root, String filter, boolean changesAllowed) {
        String f = filter == null ? "" : filter.trim().toLowerCase(Locale.ROOT);
        List<LoggerLevel> out = new ArrayList<>();
        int matched = 0;
        for (Map.Entry<String, JsonNode> e : root.path("loggers").properties()) {
            LoggerLevel level = level(e.getKey(), e.getValue());
            boolean match = f.isEmpty() ? level.configuredLevel() != null
                    : e.getKey().toLowerCase(Locale.ROOT).contains(f);
            if (match) {
                matched++;
                if (out.size() < MAX_LOGGERS) {
                    out.add(level);
                }
            }
        }
        return new LoggersView(app, f.isEmpty() ? null : f, matched, out, matched > out.size(), changesAllowed);
    }

    /**
     * @param level a level, or RESET to go back to the parent's level
     */
    public LevelChange setLevel(String app, String logger, String level) {
        if (!allowChanges) {
            throw new ActuatorException("Changing log levels is turned off for this server. To allow it, start "
                    + "the server with ACTUATOR_ALLOW_LOG_CHANGES=true.");
        }
        String loggerName = logger == null ? "" : logger.trim();
        if (!LOGGER_NAME.matcher(loggerName).matches()) {
            throw new IllegalArgumentException("'" + logger + "' is not a logger name, e.g. com.example.orders "
                    + "or ROOT.");
        }
        String wanted = level == null ? "" : level.trim().toUpperCase(Locale.ROOT);
        if (!LEVELS.contains(wanted) && !"RESET".equals(wanted)) {
            throw new IllegalArgumentException("Level '" + level + "' is not one of TRACE, DEBUG, INFO, WARN, "
                    + "ERROR, OFF or RESET.");
        }
        String name = client.resolve(app);
        String path = "loggers/" + ActuatorClient.segment(loggerName);
        LoggerLevel before = level(loggerName, client.get(name, path));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("configuredLevel", "RESET".equals(wanted) ? null : wanted);
        client.post(name, path, body);
        LoggerLevel after = level(loggerName, client.get(name, path));
        return new LevelChange(name, loggerName, before, after);
    }

    static LoggerLevel level(String name, JsonNode node) {
        JsonNode configured = node.path("configuredLevel");
        return new LoggerLevel(name, configured.isString() ? configured.asString() : null,
                node.path("effectiveLevel").asString(null));
    }
}
