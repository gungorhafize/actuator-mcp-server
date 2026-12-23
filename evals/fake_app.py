"""A fake Spring Boot application: serves fixed Actuator data over HTTP, so every eval run sees the same numbers.

Metrics are kept as single meters (name, tags, statistics) and combined the way Actuator does it: a request with
tags adds up the matching meters, and lists the tags that can still narrow the result.
"""

import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qsl, unquote, urlsplit

JSON = "application/vnd.spring-boot.actuator.v3+json"
MB = 1024 * 1024


def frame(where):
    """'com.example.shop.StockService.reserve:42' as a stack trace element."""
    method, line = where.rsplit(":", 1)
    cls, name = method.rsplit(".", 1)
    return {"className": cls, "methodName": name, "fileName": cls.rsplit(".", 1)[1].split("$")[0] + ".java",
            "lineNumber": int(line), "nativeMethod": False}


def thread(id, name, state, *stack, lock=None, owner=None):
    return {"threadId": id, "threadName": name, "threadState": state, "stackTrace": [frame(f) for f in stack],
            "lockName": lock, "lockOwnerId": owner[0] if owner else -1, "lockOwnerName": owner[1] if owner else None}


def idle_threads(first_id=100, count=4):
    return [thread(first_id + i, f"http-nio-8080-exec-{90 + i}", "WAITING", "jdk.internal.misc.Unsafe.park:-2",
                   "java.util.concurrent.locks.LockSupport.park:341",
                   "org.apache.tomcat.util.threads.TaskQueue.take:117", "java.lang.Thread.run:840")
            for i in range(count)]


class App:
    """The state of one application. Starts healthy; a scenario changes what it needs."""

    def __init__(self, name="shop"):
        self.name = name
        self.health = {"status": "UP", "components": {
            "db": {"status": "UP", "details": {"database": "PostgreSQL", "validationQuery": "isValid()"}},
            "diskSpace": {"status": "UP", "details": {"total": 500 * 1024 * MB, "free": 320 * 1024 * MB}},
            "ping": {"status": "UP"}}}
        self.hidden = set()  # endpoints that are not exposed
        self.threads = idle_threads()
        self.sources = [("Config resource 'class path resource [application.yml]' via location 'classpath:/'", {
            "server.port": "8080",
            "spring.application.name": name,
            "spring.datasource.url": "jdbc:postgresql://db.internal:5432/shop",
            "spring.datasource.username": "shop",
            "management.endpoints.web.exposure.include": "health,metrics,loggers,env,threaddump"})]
        self.loggers = {"ROOT": {"configuredLevel": "INFO", "effectiveLevel": "INFO"},
                        "com.example": {"effectiveLevel": "INFO"},
                        "com.example.orders": {"effectiveLevel": "INFO"}}
        self.meters = []
        self.set("process.uptime", VALUE=6 * 3600)
        self.set("system.cpu.count", VALUE=4)
        self.cpu(0.12, 0.21)
        self.memory(used_mb=310, max_mb=1024, after_gc=0.22)
        self.gc(pauses=240, total_s=1.9, max_s=0.012)
        self.thread_states(runnable=9, blocked=0, waiting=14, timed_waiting=11)
        self.pool(active=1, maximum=10)
        self.http("/api/orders", ok=5200, average_ms=24, max_ms=80)
        self.http("/api/orders/{id}", ok=2600, average_ms=11, max_ms=45)
        self.http("/api/products", ok=3900, average_ms=18, max_ms=70)

    # --- metrics ---

    def set(self, name, tags=None, **stats):
        """Adds a meter, or replaces the one with the same name and tags."""
        tags = tags or {}
        self.meters = [m for m in self.meters if (m[0], m[1]) != (name, tags)]
        self.meters.append((name, tags, stats))

    def cpu(self, process, system):
        self.set("process.cpu.usage", VALUE=process)
        self.set("system.cpu.usage", VALUE=system)

    def memory(self, used_mb, max_mb, after_gc):
        self.set("jvm.memory.used", {"area": "heap", "id": "G1 Old Gen"}, VALUE=used_mb * MB)
        self.set("jvm.memory.used", {"area": "nonheap", "id": "Metaspace"}, VALUE=142 * MB)
        self.set("jvm.memory.max", {"area": "heap", "id": "G1 Old Gen"}, VALUE=max_mb * MB)
        self.set("jvm.memory.max", {"area": "nonheap", "id": "Metaspace"}, VALUE=512 * MB)
        self.set("jvm.memory.usage.after.gc", {"area": "heap", "pool": "long-lived"}, VALUE=after_gc)

    def gc(self, pauses, total_s, max_s):
        self.set("jvm.gc.pause", {"cause": "G1 Evacuation Pause"}, COUNT=pauses, TOTAL_TIME=total_s, MAX=max_s)

    def thread_states(self, **states):
        for state, n in states.items():
            self.set("jvm.threads.states", {"state": state.replace("_", "-")}, VALUE=n)
        self.set("jvm.threads.live", VALUE=sum(states.values()))

    def pool(self, active, maximum, pending=0, timeouts=0):
        tags = {"pool": "HikariPool-1"}
        self.set("hikaricp.connections.active", tags, VALUE=active)
        self.set("hikaricp.connections.max", tags, VALUE=maximum)
        self.set("hikaricp.connections.idle", tags, VALUE=maximum - active)
        self.set("hikaricp.connections.pending", tags, VALUE=pending)
        self.set("hikaricp.connections.timeout", tags, COUNT=timeouts)

    def http(self, uri, ok, average_ms, max_ms, server_errors=0, client_errors=0, method="GET"):
        self.meters = [m for m in self.meters if m[0] != "http.server.requests" or m[1]["uri"] != uri]
        for count, outcome, status in ((ok, "SUCCESS", "200"), (client_errors, "CLIENT_ERROR", "404"),
                                       (server_errors, "SERVER_ERROR", "500")):
            if count:
                self.set("http.server.requests",
                         {"uri": uri, "method": method, "outcome": outcome, "status": status},
                         COUNT=count, TOTAL_TIME=count * average_ms / 1000, MAX=max_ms / 1000)

    def read_metric(self, name, tags):
        """Actuator's answer for one metric, or None (404) when no meter matches."""
        found = [m for m in self.meters if m[0] == name and all(m[1].get(k) == v for k, v in tags)]
        if not found:
            return None
        stats = {}
        for _, _, values in found:
            for k, v in values.items():
                stats[k] = max(stats.get(k, 0), v) if k == "MAX" else stats.get(k, 0) + v
        available = {}
        for _, meter_tags, _ in found:
            for k, v in meter_tags.items():
                if k not in dict(tags):
                    available.setdefault(k, set()).add(v)
        return {"name": name, "measurements": [{"statistic": k, "value": v} for k, v in stats.items()],
                "availableTags": [{"tag": k, "values": sorted(v)} for k, v in sorted(available.items())]}

    # --- the other endpoints ---

    def env(self):
        return {"activeProfiles": ["prod"], "propertySources": [
            {"name": name, "properties": {k: {"value": v} for k, v in props.items()}} for name, props in self.sources]}

    def answer(self, path, query):
        """(status, body) for a GET below /actuator."""
        endpoint, _, rest = path.partition("/")
        endpoints = [e for e in ("health", "metrics", "loggers", "env", "threaddump") if e not in self.hidden]
        if not endpoint:
            return 200, {"_links": {e: {"href": f"/actuator/{e}", "templated": False} for e in ["self", *endpoints]}}
        body = None
        if endpoint not in endpoints:
            body = None
        elif endpoint == "health":
            return (200 if self.health["status"] == "UP" else 503), self.health
        elif endpoint == "metrics" and rest:
            body = self.read_metric(rest, [tuple(v.split(":", 1)) for k, v in query if k == "tag"])
        elif endpoint == "metrics":
            body = {"names": sorted({m[0] for m in self.meters})}
        elif endpoint == "loggers" and rest:
            body = self.loggers.get(rest)
        elif endpoint == "loggers":
            body = {"levels": ["OFF", "ERROR", "WARN", "INFO", "DEBUG", "TRACE"], "loggers": self.loggers}
        elif endpoint == "env":
            body = self.env()
        elif endpoint == "threaddump":
            body = {"threads": self.threads}
        return (404, None) if body is None else (200, body)


class Server:
    """Serves an App on a free local port and records every write."""

    def __init__(self, app):
        self.writes = []
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                url = urlsplit(self.path)
                path = unquote(url.path).removeprefix("/actuator").strip("/")
                self.reply(*app.answer(path, parse_qsl(url.query)))

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or "{}")
                logger = unquote(self.path).removeprefix("/actuator/loggers/")
                outer.writes.append({"path": self.path, "body": body})
                level = body.get("configuredLevel")
                app.loggers[logger] = {"configuredLevel": level, "effectiveLevel": level or "INFO"}
                self.reply(204, None)

            def reply(self, status, body):
                data = b"" if body is None else json.dumps(body).encode()
                self.send_response(status)
                self.send_header("Content-Type", JSON)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def log_message(self, *args):
                pass

        self.http = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self.http.server_port}/actuator"

    def __enter__(self):
        threading.Thread(target=self.http.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True).start()
        return self

    def __exit__(self, *exc):
        self.http.shutdown()
        self.http.server_close()
