package dev.actuatormcp;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.web.client.RestClient;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import dev.actuatormcp.client.ActuatorClient;
import dev.actuatormcp.client.ActuatorProperties;

/**
 * A local HTTP server that imitates a Spring Boot application's Actuator under /actuator. Answers are set
 * per path (with the raw query, e.g. {@code metrics/jvm.memory.used?tag=area%3Aheap}); anything else is 404.
 */
public final class FakeActuator implements AutoCloseable {

    public static final String JSON = "application/vnd.spring-boot.actuator.v3+json";

    public record Answer(int status, String contentType, String body) {
    }

    /** One request as the server saw it. */
    public record Request(String method, String path, String authorization, String body) {
    }

    private final HttpServer server;
    private final Map<String, Answer> answers = new ConcurrentHashMap<>();
    public final List<Request> requests = new CopyOnWriteArrayList<>();

    public FakeActuator() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/actuator", this::handle);
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/actuator";
    }

    /** Answers {@code path} (relative to /actuator, "" for the root) with JSON. */
    public FakeActuator json(String path, String body) {
        return answer(path, 200, JSON, body);
    }

    public FakeActuator answer(String path, int status, String contentType, String body) {
        answers.put(path, new Answer(status, contentType, body));
        return this;
    }

    /** A metric with the given statistics, e.g. {@code metric("jvm.memory.used", "VALUE", 5.0)}. */
    public FakeActuator metric(String pathAfterMetrics, Object... statisticsAndValues) {
        StringBuilder m = new StringBuilder();
        for (int i = 0; i < statisticsAndValues.length; i += 2) {
            if (m.length() > 0) {
                m.append(',');
            }
            m.append("{\"statistic\":\"").append(statisticsAndValues[i]).append("\",\"value\":")
                    .append(statisticsAndValues[i + 1]).append('}');
        }
        String name = pathAfterMetrics.contains("?") ? pathAfterMetrics.substring(0, pathAfterMetrics.indexOf('?'))
                : pathAfterMetrics;
        return json("metrics/" + pathAfterMetrics, "{\"name\":\"" + name + "\",\"measurements\":[" + m
                + "],\"availableTags\":[]}");
    }

    public static String fixture(String name) {
        try (InputStream in = FakeActuator.class.getResourceAsStream("/fixtures/" + name)) {
            if (in == null) {
                throw new IllegalArgumentException("No fixture " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A client with one application, "shop", pointing at this server. */
    public ActuatorClient client() {
        return client(new ActuatorProperties.App(url(), null, null, null));
    }

    public ActuatorClient client(ActuatorProperties.App app) {
        return new ActuatorClient(RestClient.builder(), properties(Map.of("shop", app), false));
    }

    public static ActuatorProperties properties(Map<String, ActuatorProperties.App> apps, boolean allowChanges) {
        return new ActuatorProperties(apps, Duration.ofSeconds(2), Duration.ofSeconds(2), allowChanges);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getRawPath().substring("/actuator".length());
        path = path.startsWith("/") ? path.substring(1) : path;
        String query = exchange.getRequestURI().getRawQuery();
        String key = query == null ? path : path + "?" + query;
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        requests.add(new Request(exchange.getRequestMethod(), key,
                exchange.getRequestHeaders().getFirst("Authorization"), body));
        Answer a = answers.get(key);
        if (a == null) {
            a = new Answer(404, JSON, "");
        }
        if ("POST".equals(exchange.getRequestMethod()) && a.status() == 200) {
            a = new Answer(204, null, "");
        }
        byte[] out = a.body().getBytes(StandardCharsets.UTF_8);
        if (a.contentType() != null) {
            exchange.getResponseHeaders().add("Content-Type", a.contentType());
        }
        exchange.sendResponseHeaders(a.status(), out.length == 0 ? -1 : out.length);
        try (OutputStream o = exchange.getResponseBody()) {
            o.write(out);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
