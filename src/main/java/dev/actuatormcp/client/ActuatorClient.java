package dev.actuatormcp.client;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads and, for loggers, writes a Spring Boot application's Actuator endpoints. Errors become
 * {@link ActuatorException}s that say how to fix them: which endpoint to expose, which credentials to set.
 * Credentials travel only in the Authorization header and never appear in a message.
 */
@Component
public class ActuatorClient {

    static final ObjectMapper JSON = JsonMapper.builder().build();

    private final RestClient http;
    private final Map<String, ActuatorProperties.App> apps;

    public ActuatorClient(RestClient.Builder builder, ActuatorProperties props) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(props.connectTimeout());
        requestFactory.setReadTimeout(props.readTimeout());
        this.http = builder
                .requestFactory(requestFactory)
                .defaultHeader(HttpHeaders.USER_AGENT, "actuator-mcp-server")
                .build();
        Map<String, ActuatorProperties.App> configured = new TreeMap<>();
        props.apps().forEach((name, app) -> {
            if (app != null && app.hasUrl()) {
                configured.put(name, withoutUserInfo(app));
            }
        });
        this.apps = Collections.unmodifiableMap(configured);
    }

    /** Configured application names, sorted. */
    public List<String> appNames() {
        return new ArrayList<>(apps.keySet());
    }

    /** The name to use for {@code app}: itself if configured, or the only application when it is blank. */
    public String resolve(String app) {
        if (apps.isEmpty()) {
            throw new ActuatorException("No application is configured. Set ACTUATOR_URL, e.g. "
                    + "http://localhost:8080/actuator, or actuator.apps.<name>.url.");
        }
        if (app == null || app.isBlank()) {
            if (apps.size() == 1) {
                return apps.keySet().iterator().next();
            }
            throw new ActuatorException("Several applications are configured; name one with `app`: "
                    + String.join(", ", apps.keySet()) + ".");
        }
        String name = app.trim();
        if (!apps.containsKey(name)) {
            throw new ActuatorException("No application named '" + name + "'. Configured: "
                    + String.join(", ", apps.keySet()) + ".");
        }
        return name;
    }

    /** The application's Actuator base URL, without any user info, safe to show. */
    public String displayUrl(String app) {
        return redact(apps.get(resolve(app)).url());
    }

    /** GETs the Actuator root, whose {@code _links} list the exposed endpoints. */
    public JsonNode root(String app) {
        return get(app, "");
    }

    /** GETs an endpoint, e.g. {@code health} or {@code metrics/jvm.memory.used?tag=area%3Aheap}. */
    public JsonNode get(String app, String path) {
        return call(app, path, Mode.REQUIRED, null).orElseThrow();
    }

    /** Like {@link #get}, but a 404 (e.g. a metric with no data) is an empty result instead of an error. */
    public Optional<JsonNode> find(String app, String path) {
        return call(app, path, Mode.OPTIONAL, null);
    }

    /** GETs the health endpoint, which answers 503 with a normal body while the application is DOWN. */
    public JsonNode health(String app) {
        return call(app, "health", Mode.HEALTH, null).orElseThrow();
    }

    /** POSTs a JSON body, e.g. to {@code loggers/com.example}. */
    public void post(String app, String path, Object body) {
        call(app, path, Mode.REQUIRED, body);
    }

    /** Encodes one path segment, e.g. a metric or logger name. */
    public static String segment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** Encodes a query parameter value. */
    public static String param(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private enum Mode { REQUIRED, OPTIONAL, HEALTH }

    private Optional<JsonNode> call(String app, String path, Mode mode, Object body) {
        String name = resolve(app);
        ActuatorProperties.App target = apps.get(name);
        String base = stripSlash(target.url());
        URI uri = URI.create(path.isEmpty() ? base : base + "/" + path);
        String shown = path.isEmpty() ? redact(base) : redact(base) + "/" + path;
        try {
            RestClient.RequestHeadersSpec<?> request;
            if (body == null) {
                request = http.get().uri(uri).accept(MediaType.APPLICATION_JSON).headers(h -> authenticate(h, target));
            } else {
                request = http.post().uri(uri).accept(MediaType.APPLICATION_JSON).headers(h -> authenticate(h, target))
                        .contentType(MediaType.APPLICATION_JSON).body(JSON.writeValueAsBytes(body));
            }
            byte[] bytes = request.exchange((req, response) -> {
                int status = response.getStatusCode().value();
                if (status == 404 && mode == Mode.OPTIONAL) {
                    return null;
                }
                if (status == 404 && path.isEmpty()) {
                    throw new ActuatorException(name + " has no Actuator at " + shown
                            + ". Check the URL: it usually ends in /actuator, e.g. http://localhost:8080/actuator.");
                }
                if (status == 404) {
                    throw new ActuatorException(name + " has no Actuator endpoint at " + shown
                            + ". Expose it in that application with management.endpoints.web.exposure.include="
                            + endpointOf(path) + " (or add it to the existing list).");
                }
                if (status == 401 || status == 403) {
                    throw new ActuatorException(name + " refused the request (HTTP " + status + ") to " + shown
                            + ". Set ACTUATOR_USERNAME and ACTUATOR_PASSWORD, or ACTUATOR_TOKEN, for this server.");
                }
                boolean ok = response.getStatusCode().is2xxSuccessful() || (status == 503 && mode == Mode.HEALTH);
                if (!ok) {
                    throw new ActuatorException(name + " answered HTTP " + status + " for " + shown);
                }
                if (body != null) {
                    return new byte[0];
                }
                MediaType type = response.getHeaders().getContentType();
                if (type != null && !type.getSubtype().contains("json")) {
                    throw new ActuatorException(name + " answered " + type + " instead of JSON for " + shown
                            + ". The endpoints may be behind a login page; this server supports HTTP Basic "
                            + "and bearer tokens.");
                }
                return response.getBody().readAllBytes();
            });
            if (bytes == null) {
                return Optional.empty();
            }
            if (body != null) {
                return Optional.of(JSON.nullNode());
            }
            return Optional.of(JSON.readTree(bytes));
        } catch (ResourceAccessException e) {
            throw new ActuatorException("Could not reach " + name + " at " + redact(base)
                    + ". Is the application running? (" + rootMessage(e) + ")", e);
        } catch (JacksonException e) {
            throw new ActuatorException(name + " answered something that is not JSON for " + shown, e);
        } catch (RestClientException e) {
            throw new ActuatorException("Could not read " + name + "'s answer for " + shown + ": "
                    + rootMessage(e), e);
        }
    }

    /**
     * Moves user info out of the URL (http://user:password@host/actuator) into HTTP Basic credentials, so it is
     * sent in a header and never appears in a URL or a message.
     */
    static ActuatorProperties.App withoutUserInfo(ActuatorProperties.App app) {
        URI u;
        try {
            u = new URI(app.url().trim());
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Actuator URL is not valid: " + redact(app.url()), e);
        }
        String info = u.getUserInfo();
        if (info == null) {
            return app;
        }
        String url = redact(app.url().trim());
        if (app.hasBasicAuth() || app.hasToken()) {
            return new ActuatorProperties.App(url, app.username(), app.password(), app.token());
        }
        int colon = info.indexOf(':');
        String user = colon < 0 ? info : info.substring(0, colon);
        String password = colon < 0 ? "" : info.substring(colon + 1);
        return new ActuatorProperties.App(url, user, password, null);
    }

    /** The innermost cause's message, e.g. "Connection refused", which names no URL. */
    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }

    private static void authenticate(HttpHeaders headers, ActuatorProperties.App target) {
        if (target.hasToken()) {
            headers.setBearerAuth(target.token().trim());
        } else if (target.hasBasicAuth()) {
            String password = target.password() == null ? "" : target.password();
            headers.set(HttpHeaders.AUTHORIZATION, "Basic " + Base64.getEncoder()
                    .encodeToString((target.username() + ":" + password).getBytes(StandardCharsets.UTF_8)));
        }
    }

    private static String endpointOf(String path) {
        int end = path.length();
        for (char c : new char[] {'/', '?'}) {
            int i = path.indexOf(c);
            if (i >= 0 && i < end) {
                end = i;
            }
        }
        return path.substring(0, end);
    }

    /** Removes user info (user:password@) from a URL. */
    static String redact(String url) {
        try {
            URI u = new URI(url);
            if (u.getRawUserInfo() == null) {
                return url;
            }
            return new URI(u.getScheme(), null, u.getHost(), u.getPort(), u.getPath(), u.getQuery(), null).toString();
        } catch (URISyntaxException e) {
            return url.replaceAll("//[^/@]*@", "//");
        }
    }

    private static String stripSlash(String url) {
        String u = url.trim();
        return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
    }
}
