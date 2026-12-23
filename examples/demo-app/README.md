# demo-shop

A small Spring Boot shop with problems built in, to try
[actuator-mcp-server](../../README.md) on. It generates its own traffic, so there is always something to
look at.

```bash
# from the repository root
./mvnw -f examples/demo-app/pom.xml spring-boot:run
```

It listens on port 8080 and exposes Actuator at `http://localhost:8080/actuator`.

## What is wrong with it

| Endpoint | Problem | What the MCP server shows |
|---|---|---|
| `GET /api/reports/daily` | Holds a database connection for 1.5 to 3 seconds, and the pool has only 3 connections | Connection timeouts and threads waiting in `ConcurrentBag.borrow` (`diagnose_performance`, `get_thread_dump`) |
| `GET /api/inventory` | A `synchronized` method that works for 0.8 s, so callers queue on one lock | BLOCKED threads and the thread that holds the lock |
| `POST /api/payments` | Fails about one time in four, like a flaky payment provider | Server errors (5xx) per endpoint |
| `GET /api/orders/{id}` | Ids above 5 do not exist | Client errors (4xx) |
| `GET /api/orders` | Nothing; fast on its own, but slows down when the reports take every connection | A slow recent maximum next to a low average |

`shop.payment.api-key` and `spring.datasource.password` are in the configuration so you can see that
`get_environment` masks them. The demo sets `management.endpoint.env.show-values=always`; don't do that in a
real application.

## Settings

| Property | Default | Meaning |
|---|---|---|
| `shop.traffic.enabled` | `true` | Six background threads call the endpoints every 100 to 400 ms |
| `spring.datasource.hikari.maximum-pool-size` | `3` | Small on purpose |

To make the database problem worse, run a few reports at once:

```bash
for i in $(seq 1 10); do curl -s -o /dev/null localhost:8080/api/reports/daily & done
```
