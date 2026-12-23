package dev.actuatormcp.diagnostics;

import java.util.List;
import java.util.Map;

/**
 * @param components every health indicator, nested ones named with a slash (e.g. db/primary)
 * @param problems   names of the components that are not UP
 * @param hint       set when details are hidden by the application's configuration
 */
public record HealthReport(String app, String status, List<Component> components, List<String> problems,
        String hint) {

    public record Component(String name, String status, Map<String, Object> details) {
    }
}
