# actuator-mcp-server

[![CI](https://github.com/gungorhafize/actuator-mcp-server/actions/workflows/ci.yml/badge.svg)](https://github.com/gungorhafize/actuator-mcp-server/actions/workflows/ci.yml)
![Java 17+](https://img.shields.io/badge/Java-17%2B-blue)
![Spring Boot 4](https://img.shields.io/badge/Spring%20Boot-4.2-brightgreen)
![MCP](https://img.shields.io/badge/MCP-stdio-purple)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

**Ask Claude why your Spring Boot application is slow, and get an answer backed by its own metrics.**

`actuator-mcp-server` is an [MCP](https://modelcontextprotocol.io) server that connects Claude and other LLM
clients to the **Actuator** endpoints of running Spring Boot applications. It checks health, heap and
garbage collection, CPU, blocked threads, the database connection pool, HTTP error rates and slow endpoints,
and turns them into findings an assistant can explain: what is wrong, the numbers that show it, and where
to look next.

Built with Java 17, Spring Boot 4 and Spring AI's MCP server support. 🇹🇷 [Türkçe özet aşağıda](#türkçe).

## Contents

- [Why](#why)
- [How it works](#how-it-works)
- [Tools](#tools)
- [A typical investigation](#a-typical-investigation)
- [Quick start](#quick-start)
- [Preparing the application you want to inspect](#preparing-the-application-you-want-to-inspect)
- [Security](#security)
- [Troubleshooting](#troubleshooting)
- [Design notes](#design-notes)
- [Configuration](#configuration)
- [Testing](#testing)
- [Limitations and roadmap](#limitations-and-roadmap)
- [Türkçe](#türkçe)

## Why

When a production application slows down, the signals are all there in Actuator: memory, GC, thread states,
connection pool, request timings. But they are spread over dozens of endpoints and metrics, they come as raw
JSON, and reading them together takes experience. A raw thread dump alone is hundreds of stack traces.

An LLM is good at explaining, but only if it is given the right facts. This server does the collecting and
the first interpretation, so the assistant can say *"49 requests timed out waiting for a database
connection; seven threads are holding or waiting for connections in `ReportService.daily`"* instead of
guessing.

## How it works

```mermaid
flowchart LR
    U["You: why is my app slow?"] --> C["Claude"]
    C -- "MCP over stdio" --> S["actuator-mcp-server"]
    S -- "HTTP: /actuator/health, /metrics,<br/>/threaddump, /env, /loggers" --> A["Your Spring Boot app"]
    S -- "findings + evidence + next step" --> C
    C --> U
```

1. Claude starts the server as a child process and talks MCP (JSON-RPC) with it over stdin and stdout.
2. A tool call becomes one or more HTTP calls to the application's Actuator.
3. The server checks the readings against [thresholds](#thresholds), masks secrets and returns a compact
   result instead of raw JSON.

## Tools

| Tool | What it does | Changes the app? |
|---|---|---|
| `list_apps` | Configured applications, whether each answers, and which Actuator endpoints it exposes | No |
| `diagnose_performance` | One pass over health and metrics: findings by severity, the readings behind them, the slowest endpoints, and what could not be checked | No |
| `get_health` | Overall status and every health indicator (db, diskSpace, redis …), nested ones included | No |
| `list_metrics` | Metric names, with a filter such as `jvm` or `hikari` | No |
| `get_metric` | One metric's values, narrowed with tags like `area:heap` or `uri:/api/orders` | No |
| `get_http_stats` | Requests, 5xx, 4xx, average and recent maximum time for each endpoint | No |
| `get_thread_dump` | Threads per state, deadlocks, who blocks whom, and where threads are in your own code | No |
| `get_environment` | Active profiles and properties with the source that set them; secrets always masked | No |
| `get_loggers` | Log levels: explicit ones, or every logger matching a filter | No |
| `set_log_level` | Changes a level at runtime, e.g. to DEBUG while investigating | **Yes, off by default** |

Every tool takes an optional `app`. With one application configured it can be left out.

## A typical investigation

These are real results from the [demo application](examples/demo-app) under load, shortened.

**1. "What's wrong with my application?"** → `diagnose_performance`

```json
{
  "verdict": "1 critical, 3 warnings. Most serious: 49 requests gave up waiting for a database connection.",
  "findings": [
    {
      "severity": "CRITICAL",
      "area": "database",
      "message": "49 requests gave up waiting for a database connection.",
      "evidence": "2 of 3 connections in use, 0 waiting, 49 timeouts",
      "next": "Find slow queries or connections that are not returned; a bigger pool only helps if the database can take it."
    },
    {
      "severity": "WARNING",
      "area": "http",
      "message": "/api/reports/daily is slow: 2.34 s on average over 345 requests.",
      "evidence": "average 2.34 s, slowest recent 4.59 s",
      "next": "Call get_thread_dump while it runs to see where it waits."
    }
  ],
  "readings": {
    "health": "UP",
    "heap": "82 MB used of 4,096 MB max (2%)",
    "gc": "3 pauses, 0.1 s in total (0% of uptime), longest recent 32 ms",
    "cpu": "process 7%, whole machine 66%",
    "connectionPool": "2 of 3 connections in use, 0 waiting, 49 timeouts",
    "httpRequests": "3029 requests, average 483 ms, slowest recent 5.54 s, 151 server errors (5xx), 208 client errors (4xx)"
  }
}
```

Memory, GC and CPU are fine; the database pool is not.

**2. "Why? Look at the threads."** → `get_thread_dump`

```json
{
  "threads": 52,
  "byState": { "BLOCKED": 2, "RUNNABLE": 9, "TIMED_WAITING": 30, "WAITING": 11 },
  "deadlocks": [],
  "blocked": [
    {
      "thread": "http-nio-8080-exec-14",
      "waitingFor": "com.example.shop.InventoryService@62632b4c",
      "heldBy": "http-nio-8080-exec-16",
      "at": "com.example.shop.InventoryService.count(InventoryService.java:14)"
    }
  ],
  "inApplication": [
    {
      "method": "com.example.shop.ReportService.daily",
      "threads": 7,
      "states": { "TIMED_WAITING": 7 },
      "calling": "com.zaxxer.hikari.util.ConcurrentBag.borrow(ConcurrentBag.java:192)"
    },
    {
      "method": "com.example.shop.ReportService.sleep",
      "threads": 3,
      "states": { "TIMED_WAITING": 3 },
      "calling": "java.lang.Thread.sleep(Thread.java)"
    }
  ]
}
```

Seven threads in `ReportService.daily` are waiting to borrow a connection while three others hold one and
sleep: the report keeps connections far too long. Separately, `InventoryService.count` makes callers queue
on one lock.

**3. "Turn on debug logging for the shop."** → `set_log_level` (only when allowed)

```json
{
  "logger": "com.example.shop",
  "before": { "configuredLevel": null, "effectiveLevel": "INFO" },
  "after": { "configuredLevel": "DEBUG", "effectiveLevel": "DEBUG" }
}
```

## Quick start

Requirements: Java 17 or newer. Maven is not needed; the wrapper downloads it for building.

Download [`actuator-mcp-server.jar`](https://github.com/gungorhafize/actuator-mcp-server/releases/latest/download/actuator-mcp-server.jar)
from the latest release, or build it yourself:

```bash
git clone https://github.com/gungorhafize/actuator-mcp-server.git
cd actuator-mcp-server
./mvnw package
```

This builds `target/actuator-mcp-server.jar`.

### 1. Start an application to inspect

Use your own (see [Preparing the application](#preparing-the-application-you-want-to-inspect)) or the demo
shop, which has problems built in and generates its own traffic:

```bash
./mvnw -f examples/demo-app/pom.xml spring-boot:run
```

It listens on port 8080, this server's default target. See [`examples/demo-app`](examples/demo-app) for
what is wrong with it.

### 2. Connect Claude

**Claude Desktop:** add the server to `claude_desktop_config.json`
(macOS: `~/Library/Application Support/Claude/`, Windows: `%APPDATA%\Claude\`) and restart Claude.

```json
{
  "mcpServers": {
    "actuator": {
      "command": "java",
      "args": ["-jar", "/absolute/path/to/actuator-mcp-server.jar"],
      "env": {
        "ACTUATOR_URL": "http://localhost:8080/actuator"
      }
    }
  }
}
```

**Claude Code:**

```bash
claude mcp add actuator -e ACTUATOR_URL=http://localhost:8080/actuator -- java -jar /absolute/path/to/actuator-mcp-server.jar
```

**Docker:**

```bash
docker build -t actuator-mcp-server .
docker run -i --rm -e ACTUATOR_URL=http://host.docker.internal:8080/actuator actuator-mcp-server
```

Inside a container `localhost` is the container itself; `host.docker.internal` reaches your machine.

### 3. Ask

- *What's wrong with my application?*
- *Which endpoint is the slowest, and why?*
- *Is anything blocked or deadlocked right now?*
- *Which database URL does it use, and which file sets it?*
- *Is the heap close to full?*

### Several applications

`ACTUATOR_URL` configures one application, named `app`. For more, give each a name; `app` is then only there if you
set `ACTUATOR_URL` too:

```json
"args": [
  "-jar", "/path/to/actuator-mcp-server.jar",
  "--actuator.apps.orders.url=http://localhost:8081/actuator",
  "--actuator.apps.billing.url=http://localhost:8082/actuator"
]
```

Then ask *"Compare the health of orders and billing"*; the tools take `app: "orders"`.

## Preparing the application you want to inspect

The application needs Actuator and has to expose the endpoints this server reads:

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
```

```yaml
management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,loggers,env,threaddump
  endpoint:
    health:
      show-details: always   # or when-authorized
```

Expose only what you want the assistant to see. Every tool works on its own, and a missing endpoint is
reported with the line to add.

| Endpoint | Used by |
|---|---|
| `health` | `get_health`, `diagnose_performance` |
| `metrics` | `list_metrics`, `get_metric`, `get_http_stats`, `diagnose_performance` |
| `threaddump` | `get_thread_dump` |
| `env` | `get_environment` |
| `loggers` | `get_loggers`, `set_log_level` |
| `info` | no tool; optional, shown in `list_apps` when exposed |

## Security

Actuator endpoints show a lot about an application, so this server is careful with what it passes on:

- **Read-only by default.** Nine of the ten tools only read. `set_log_level` is the only one that changes
  anything, and it refuses unless the server was started with `ACTUATOR_ALLOW_LOG_CHANGES=true`. Its MCP
  annotations mark it as not read-only, and its description tells the assistant to ask the user first.
- **Secrets are masked here, too.** `get_environment` replaces the values of keys that look secret
  (`password`, `secret`, `token`, `key`, `credential` …) and the password in URLs such as
  `jdbc:postgresql://user:password@host/db`, even when the application itself is configured to show values.
- **Credentials stay in headers.** HTTP Basic (`ACTUATOR_USERNAME`, `ACTUATOR_PASSWORD`) or a bearer token
  (`ACTUATOR_TOKEN`) is sent in the `Authorization` header. A user name and password written into the URL are
  moved into that header, and URLs in results and error messages never contain them. There is a test for it.
- **Names are validated** before they go into a URL: metric names, tags and logger names cannot change the
  path that is called.
- **Don't expose Actuator to the internet.** Point this server at a local application, or at a management
  port that is only reachable from inside your network.

## Troubleshooting

Every error says what to do. The common ones:

| Message starts with | Cause | Fix |
|---|---|---|
| `Could not reach app at … Is the application running?` | Nothing listens at the URL | Start the application, or check `ACTUATOR_URL` and the port |
| `app has no Actuator at …` | The URL does not point at Actuator | Use the Actuator base URL, usually ending in `/actuator` |
| `app has no Actuator endpoint at …/threaddump` | The endpoint is not exposed | Add it to `management.endpoints.web.exposure.include` |
| `app refused the request (HTTP 401)` | Actuator is secured | Set `ACTUATOR_USERNAME` and `ACTUATOR_PASSWORD`, or `ACTUATOR_TOKEN` |
| `… answered text/html instead of JSON` | A login page answered | Allow HTTP Basic or a token for `/actuator/**`; form login is not supported |
| `Changing log levels is turned off` | `set_log_level` is disabled | Start the server with `ACTUATOR_ALLOW_LOG_CHANGES=true` |
| `get_health` shows no components | Details are hidden | `management.endpoint.health.show-details=always` |
| Values in `get_environment` are all `******` | Spring Boot hides values by default | `management.endpoint.env.show-values=always` (or `when-authorized` with Spring Security); secrets stay masked either way |

The server's own log is `actuator-mcp-server.log` in the system temp directory (on macOS, `echo $TMPDIR`).

## Design notes

- **One diagnosis instead of twenty metric calls.** An LLM that has to pick metrics one by one wanders.
  `diagnose_performance` checks a fixed list of signals against thresholds and returns findings with the
  evidence and a next step, so the assistant can explain the problem and the user can check the numbers.
- **Missing signals are not errors.** An application without a database pool or without HTTP traffic still
  gets a diagnosis; what could not be checked is listed under `notChecked`. Even without the `metrics`
  endpoint the health check runs. But when nothing at all answers, the result is an error, never a
  misleading *"no problems found"*.
- **Health is read when the application is DOWN.** Actuator answers `503` in that case, with a normal body
  that says which component failed. The client accepts 503 for the health endpoint only.
- **Per-endpoint statistics.** Actuator can filter a metric by tag but not group it, so `get_http_stats`
  reads `http.server.requests` once per URI. `/actuator/**` requests are left out because they include this
  server's own calls, which would make the application look faster than it is.
- **Thread dumps are summarized.** Threads are grouped by the first method in the application's own code
  (JDK and library packages are skipped), with what they are calling there: a connection pool's `borrow`, a
  `Thread.sleep`, a socket read. Deadlocks are found as cycles in the "waits for a lock held by" graph.
- **Useful errors.** A 404 names the property that exposes the endpoint, a 401 names the variables to set,
  a refused connection asks whether the application is running, an HTML answer points to a login page, and a
  mistyped metric name gets the closest names by edit distance (`jvm.memory.usedd` →
  `jvm.memory.used, jvm.memory.max`).
- **Clean stdout.** MCP over stdio uses stdout for the protocol, so the banner and console logging are off
  and logs go to a file.

### Thresholds

| Signal | Warning | Critical |
|---|---|---|
| Heap used / max | 85 % | 95 % |
| Heap still used after GC | 80 % | |
| Time spent in GC pauses | 10 % of uptime | 25 % |
| Longest recent GC pause | 1 s | |
| Process CPU | 75 % | 90 % |
| Threads BLOCKED | 1 or more | |
| Threads waiting for a DB connection | 1 or more | |
| DB connection timeouts | | 1 or more |
| HTTP 5xx | any | 5 %, from 20 requests on |
| Endpoint average time | 1 s | |
| Endpoint slowest recent request | 5 s | |

They are constants in
[`PerformanceDiagnosis`](src/main/java/dev/actuatormcp/diagnostics/PerformanceDiagnosis.java).

## Configuration

| Setting | Environment variable | Default |
|---|---|---|
| `actuator.apps.app.url` | `ACTUATOR_URL` | `http://localhost:8080/actuator`, if no other application is configured |
| `actuator.apps.app.username` / `password` | `ACTUATOR_USERNAME` / `ACTUATOR_PASSWORD` | none |
| `actuator.apps.app.token` | `ACTUATOR_TOKEN` | none |
| `actuator.apps.<name>.url` (and the rest) | | more applications |
| `actuator.allow-log-level-changes` | `ACTUATOR_ALLOW_LOG_CHANGES` | `false` |
| `actuator.connect-timeout` | | `3s` |
| `actuator.read-timeout` | | `15s` |

## Testing

```bash
./mvnw verify
```

52 tests, no network access needed. External calls go to a local HTTP server
([`FakeActuator`](src/test/java/dev/actuatormcp/FakeActuator.java)) that imitates Actuator.

| Test class | Covers |
|---|---|
| `ActuatorClientTest` | Basic auth and bearer tokens, credentials kept out of messages, 404 / 401 / 503 / HTML answers, an application that is not running, choosing among several applications |
| `ActuatorPropertiesTest` | Which applications `application.yml` configures: the local default, named applications, `ACTUATOR_URL` |
| `PerformanceDiagnosisTest` | A healthy application, one with every problem at once (severity order, messages), few-request error rates, missing metrics, an application that does not answer |
| `ThreadDumpAnalyzerTest` | A **real** thread dump of the demo application under load: blocked threads and the lock owner, hotspots in application code; deadlock cycles |
| `HttpStatsTest`, `MetricsTest` | Per-endpoint numbers, Actuator URIs left out, tag encoding, rejected names, typo suggestions |
| `EnvironmentServiceTest` | Secrets masked even when shown, passwords in URLs, which source wins |
| `LoggerServiceTest` | Off by default with no request sent, before and after levels, RESET |
| `HealthServiceTest`, `ActuatorToolsTest` | Nested health indicators, hidden details, reachable and unreachable applications |

CI runs the tests on Java 17 and 21 and builds the demo application.

### Project layout

```
src/main/java/dev/actuatormcp/
├── client/       ActuatorClient (HTTP, auth, error messages), ActuatorProperties
├── diagnostics/  PerformanceDiagnosis, HttpStats, Metrics, HealthService,
│                 ThreadDumpAnalyzer, EnvironmentService, LoggerService
└── tool/         ActuatorTools (the MCP tools)
examples/demo-app/  a shop with built-in problems, to try the server on
```

## Limitations and roadmap

Limitations:

- Only applications whose Actuator is reachable over HTTP with Basic auth, a bearer token or no
  authentication. A form login or OAuth2 login page is detected and reported, but not supported.
- Metrics are Micrometer's cumulative values since the application started, plus a maximum over a recent
  window of about two minutes. For trends over hours you still need Prometheus or similar.
- Thresholds are general rules of thumb, not tuned to a specific application.
- Tested with Spring Boot 4. Spring Boot 2.x and 3.x applications should work, since the endpoints' JSON
  has not changed in the parts this server reads, but this has not been tested.

Ideas for later:

- Configurable thresholds per application
- Sampling over a few seconds, to show rates (requests per second, GC per minute) instead of totals
- MCP resources for the raw endpoints, and the Streamable HTTP transport for remote use

## Türkçe

**actuator-mcp-server**, Claude gibi yapay zekâ asistanlarını çalışan **Spring Boot uygulamalarının**
**Actuator** uç noktalarına bağlayan bir MCP sunucusudur. Asistana *"Uygulamam neden yavaş?"* diye
sorduğunuzda sağlık durumunu, belleği ve çöp toplayıcıyı, CPU'yu, kilitlenen thread'leri, veri tabanı
bağlantı havuzunu, HTTP hata oranlarını ve yavaş uç noktaları kontrol eder. Sonra ne olduğunu, bunu
gösteren sayıları ve bir sonraki adımı söyler.

### Neden?

Canlı ortamda bir uygulama yavaşladığında gerekli bilgiler Actuator'da vardır, ama onlarca uç noktaya ve
metriğe dağılmış, ham JSON olarak durur. Tek bir thread dump bile yüzlerce stack trace'tir. Bu sunucu veriyi
toplar, ilk yorumu yapar ve asistana tahmin yürütmek yerine somut bulgular verir.

### Başlıca araçlar

- **`diagnose_performance`:** Tek çağrıda bütün sinyalleri eşik değerleriyle karşılaştırır. Her bulgu için
  önem derecesini, dayandığı sayıları ve bir sonraki adımı verir.
- **`get_thread_dump`:** Yüzlerce stack trace yerine özet verir: hangi thread hangi kilidi bekliyor, kilit
  kimde ve thread'ler uygulamanın kendi kodunun neresinde.
- **`get_http_stats`:** Her uç nokta için istek sayısını, hataları, ortalama ve en uzun süreyi verir.
- **`get_environment`:** Aktif profilleri ve ayarları, hangi dosyadan geldikleriyle birlikte gösterir.
  Şifreler her zaman maskelenir.

### Hızlı başlangıç

Java 17 veya üstü yeterlidir. Hazır
[`actuator-mcp-server.jar`](https://github.com/gungorhafize/actuator-mcp-server/releases/latest/download/actuator-mcp-server.jar)
dosyasını indirebilir ya da depoyu klonlayıp kendiniz derleyebilirsiniz:

```bash
./mvnw package
./mvnw -f examples/demo-app/pom.xml spring-boot:run
```

İkinci komut, bilerek sorunlu yazılmış [demo mağaza uygulamasını](examples/demo-app) 8080 portunda başlatır.
Sunucuyu yukarıdaki [Claude Desktop ayarıyla](#2-connect-claude) bağlayıp *"Uygulamamda ne sorun var?"*
diye sorabilirsiniz.

### Kendi uygulamanız için

Uygulamaya `spring-boot-starter-actuator` bağımlılığını ekleyin ve şu ayarı yapın:

```yaml
management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,loggers,env,threaddump
  endpoint:
    health:
      show-details: always
```

Actuator şifreyle korunuyorsa `ACTUATOR_USERNAME` ve `ACTUATOR_PASSWORD` ya da `ACTUATOR_TOKEN` ortam
değişkenlerini verin.

### Güvenlik

- Araçların dokuzu yalnızca okur. Log seviyesini değiştiren `set_log_level`, sunucu
  `ACTUATOR_ALLOW_LOG_CHANGES=true` ile başlatılmadıkça çalışmaz.
- Şifreler ve anahtarlar, uygulamanın kendisi gösterse bile bu sunucu tarafından maskelenir.
- Kullanıcı adı ve şifre sadece HTTP başlığında gönderilir; sonuçlarda ve hata mesajlarında görünmez.
- Actuator'ı internete açmayın; yalnızca iç ağdan erişilebilen bir yönetim portu kullanın.

### Sık karşılaşılan hatalar

| Mesaj | Çözüm |
|---|---|
| `Is the application running?` | Uygulamayı başlatın veya `ACTUATOR_URL` adresini ve portu kontrol edin |
| `has no Actuator endpoint at …` | Uç noktayı `management.endpoints.web.exposure.include` listesine ekleyin |
| `refused the request (HTTP 401)` | `ACTUATOR_USERNAME` / `ACTUATOR_PASSWORD` veya `ACTUATOR_TOKEN` verin |
| `Changing log levels is turned off` | Sunucuyu `ACTUATOR_ALLOW_LOG_CHANGES=true` ile başlatın |

## Disclaimer

Not affiliated with VMware, Broadcom or the Spring team. Spring and Spring Boot are trademarks of Broadcom
Inc.

## License

[MIT](LICENSE)
