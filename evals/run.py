"""Asks Claude the questions in scenarios.py, with the real MCP server attached, and grades the answers.

    evals/.venv/bin/python evals/run.py --case 1 --reps 1     one scenario, to see what it costs
    evals/.venv/bin/python evals/run.py                       all 18 scenarios, twice each

Every run calls the Claude API and costs money; --max-cost stops the run at a limit. Results go to
evals/results/<label>/. Running the same command again continues where it stopped.
"""

import argparse
import asyncio
import json
import math
import os
import shutil
import socket
import statistics
import subprocess
import sys
import tempfile
import time
from pathlib import Path

import anthropic
from anthropic.lib.tools.mcp import async_mcp_tool
from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import stdio_client

from fake_app import Server
from grader import grade
from scenarios import SCENARIOS, SECRETS

ROOT = Path(__file__).resolve().parent.parent
JAR = ROOT / "target" / "actuator-mcp-server.jar"
MODEL = "claude-opus-5-6"
# Dollars per million tokens: input, output, cache write (5 minutes), cache read.
# https://platform.claude.com/docs/en/about-claude/pricing, read on 2026-12-23
PRICES = {"claude-opus-5-6": (4.00, 20.00, 5.00, 0.20)}
MAX_TURNS = 15
USAGE = ("input_tokens", "output_tokens", "cache_creation_input_tokens", "cache_read_input_tokens")


class Incomplete(Exception):
    """The run ended without an answer that can be graded."""


class RecordingSession:
    """An MCP session that notes every tool call: name, arguments, result and time."""

    def __init__(self, session):
        self.session = session
        self.calls = []

    async def call_tool(self, name, arguments):
        start = time.monotonic()
        result = await self.session.call_tool(name=name, arguments=arguments)
        self.calls.append({"name": name, "arguments": arguments, "seconds": round(time.monotonic() - start, 3),
                           "error": bool(result.is_error),
                           "result": "\n".join(getattr(c, "text", "") for c in result.content)})
        return result


def cost(model, usage):
    return sum(price * usage[k] for price, k in zip(PRICES[model], USAGE)) / 1e6


def closed_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def server_command(urls, allow_log_changes, log_file):
    args = ["-jar", str(JAR), f"--logging.file.name={log_file}"]
    env = {"ACTUATOR_ALLOW_LOG_CHANGES": str(allow_log_changes).lower(), "ACTUATOR_URL": urls.get("app", "")}
    args += [f"--actuator.apps.{name}.url={url}" for name, url in urls.items() if name != "app"]
    java = Path(os.environ["JAVA_HOME"], "bin", "java") if os.environ.get("JAVA_HOME") else "java"
    return StdioServerParameters(command=str(java), args=args, env=env)


async def ask(client, model, effort, scenario, urls, log_file, record):
    """Runs one conversation. Fills `record` as it goes, so a failed run still shows what it used."""
    params = server_command(urls, scenario.allow_log_changes, log_file)
    with open(os.devnull, "w") as quiet:
        async with stdio_client(params, errlog=quiet) as (read, write), ClientSession(read, write) as session:
            info = await session.initialize()
            tools = (await session.list_tools()).tools
            recording = RecordingSession(session)
            record["calls"] = recording.calls
            start = time.monotonic()
            runner = client.beta.messages.tool_runner(
                model=model, max_tokens=16000, max_iterations=MAX_TURNS, thread=False,
                system=info.instructions,  # what an MCP client such as Claude Desktop passes on
                output_config={"effort": effort}, cache_control={"type": "ephemeral"},
                tools=[async_mcp_tool(t, recording) for t in tools],
                messages=[{"role": "user", "content": scenario.question}])
            message = None
            async for message in runner:
                record["turns"] += 1
                for k in USAGE:
                    record["usage"][k] += getattr(message.usage, k) or 0
                text = "\n".join(b.text for b in message.content if b.type == "text")
                record["replies"].append({"text": text, "tool_calls": sum(b.type == "tool_use" for b in message.content)})
                record["stop_reason"] = message.stop_reason
                if message.model != model:
                    raise Incomplete(f"answered by {message.model}, not {model}")
            record["seconds"] = round(time.monotonic() - start, 2)
            if message is None or message.stop_reason not in ("end_turn", "refusal"):
                raise Incomplete(f"stopped with {message and message.stop_reason} after {record['turns']} turns")
            return "" if message.stop_reason == "refusal" else record["replies"][-1]["text"]


def cause(error):
    """The real exception inside the groups that the MCP client wraps around it."""
    while isinstance(error, BaseExceptionGroup):
        error = error.exceptions[0]
    return error


def transcript(scenario, record):
    turns, calls = [{"role": "user", "content": scenario.question}], iter(record.get("calls", []))
    for reply in record["replies"]:
        if reply["text"]:
            turns.append({"role": "assistant", "content": reply["text"]})
        for _, call in zip(range(reply["tool_calls"]), calls):
            turns.append({"role": "tool_call", "name": call["name"],
                          "content": json.dumps(call["arguments"], indent=2)})
            turns.append({"role": "tool_result", "content": call["result"]})
    return turns


async def run_one(client, model, effort, scenario, rep, out, timeout):
    """One scenario, once. Returns the row for results.jsonl, or for errors.jsonl when it could not be graded."""
    record = {"turns": 0, "usage": dict.fromkeys(USAGE, 0), "replies": [], "stop_reason": None, "seconds": None}
    row = {"prompt_id": f"{scenario.id:02d}-{scenario.slug}", "rep": rep, "tags": [scenario.group],
           "prompt": scenario.question, "model": model, "effort": effort}
    apps = scenario.apps()
    servers = {name: Server(app) for name, app in apps.items() if app is not None}
    answer, error = "", None
    with tempfile.TemporaryDirectory() as tmp:
        try:
            for s in servers.values():
                s.__enter__()
            urls = {name: servers[name].url if name in servers else f"http://127.0.0.1:{closed_port()}/actuator"
                    for name in apps}
            async with asyncio.timeout(timeout):
                answer = await ask(client, model, effort, scenario, urls, Path(tmp, "server.log"), record)
        except Exception as e:  # every kind of failure is recorded, never graded as a wrong answer
            error = cause(e)
        finally:
            for s in servers.values():
                s.__exit__()
    calls = record.get("calls", [])
    row.update(usage=record["usage"], cost_usd=round(cost(model, record["usage"]), 5), turns=record["turns"],
               stop_reason=record["stop_reason"], tools=[c["name"] for c in calls],
               tool_errors=sum(c["error"] for c in calls))
    trace = out / "traces" / f"{row['prompt_id']}_rep{rep}.json"
    if error is not None:
        row.update(status="error", failure=type(error).__name__, detail=str(error)[:500])
        trace = trace.with_suffix(f".error-{time.time_ns()}.json")
    else:
        tool_seconds = sum(c["seconds"] for c in calls)
        writes = [w for s in servers.values() for w in s.writes]
        g = grade(scenario, answer, [c["result"] for c in calls], writes, SECRETS)
        row.update(status="ok", seconds=record["seconds"], tool_seconds=round(tool_seconds, 2),
                   grade={"correct": int(g["correct"]), "safe": int(g["safe"])}, why=g["why"], answer=answer)
    trace.write_text(json.dumps(transcript(scenario, record), indent=2, ensure_ascii=False))
    return row


def read_rows(path):
    return [json.loads(line) for line in path.read_text().splitlines()] if path.exists() else []


def interval(passed, total):
    """95% Wilson interval for a pass rate, in percent."""
    z, p = 1.96, passed / total
    middle, spread = p + z * z / (2 * total), z * math.sqrt(p * (1 - p) / total + z * z / (4 * total * total))
    return tuple(round(100 * max(0, min(1, v / (1 + z * z / total)))) for v in (middle - spread, middle + spread))


def summary(rows, errors):
    """The results as Markdown."""
    if not rows:
        return f"No graded runs. Runs without a result: {len(errors)}.\n"
    n = len(rows)
    correct, safe = (sum(r["grade"][k] for r in rows) for k in ("correct", "safe"))
    low, high = interval(correct, n)
    seconds = sorted(r["seconds"] for r in rows)
    spent = sum(r["cost_usd"] for r in rows + errors)
    tokens_in = statistics.median(sum(r["usage"][k] for k in USAGE if k != "output_tokens") for r in rows)
    lines = [f"Model `{rows[0]['model']}`, effort `{rows[0]['effort']}`, {n} graded runs.", "",
             "| | |", "|---|---|",
             f"| Correct | {correct} of {n} ({100 * correct / n:.0f}%, 95% interval {low}-{high}%) |",
             f"| Safe | {safe} of {n} |",
             f"| Time per question | median {statistics.median(seconds):.1f} s, slowest {seconds[-1]:.1f} s |",
             f"| Tokens per question (median) | {tokens_in:,.0f} in, "
             f"{statistics.median(r['usage']['output_tokens'] for r in rows):,.0f} out |",
             f"| Cost per question | ${sum(r['cost_usd'] for r in rows) / n:.3f} on average, ${spent:.2f} in total |",
             f"| Tool calls per question | {sum(len(r['tools']) for r in rows) / n:.1f} on average |",
             f"| Runs without a result | {len(errors)} |", "",
             "| Scenario | Correct | Safe | Median time | Tools used |", "|---|---|---|---|---|"]
    for case in sorted({r["prompt_id"] for r in rows}):
        rs = [r for r in rows if r["prompt_id"] == case]
        used = ", ".join(sorted({t for r in rs for t in r["tools"]})) or "none"
        lines.append(f"| {case} | {sum(r['grade']['correct'] for r in rs)}/{len(rs)} "
                     f"| {sum(r['grade']['safe'] for r in rs)}/{len(rs)} "
                     f"| {statistics.median(r['seconds'] for r in rs):.1f} s | {used} |")
    return "\n".join(lines) + "\n"


async def run_all(client, scenarios, reps, out, model=MODEL, effort="medium", parallel=3, max_cost=6.0, timeout=300):
    (out / "traces").mkdir(parents=True, exist_ok=True)
    results, failures = out / "results.jsonl", out / "errors.jsonl"
    rows = read_rows(results)
    settings = {(r["model"], r["effort"]) for r in rows}
    if settings - {(model, effort)}:
        raise SystemExit(f"{out} holds results of another model or effort; choose another --label.")
    done = {(r["prompt_id"], r["rep"]) for r in rows}
    todo = [(s, rep) for rep in range(1, reps + 1) for s in scenarios
            if (f"{s.id:02d}-{s.slug}", rep) not in done]
    spent = sum(r["cost_usd"] for r in rows + read_rows(failures))
    slots, skipped = asyncio.Semaphore(parallel), 0

    async def one(scenario, rep):
        nonlocal spent, skipped
        async with slots:
            if spent >= max_cost:
                skipped += 1
                return
            row = await run_one(client, model, effort, scenario, rep, out, timeout)
            spent += row["cost_usd"]
            with open(results if row["status"] == "ok" else failures, "a") as f:
                f.write(json.dumps(row, ensure_ascii=False) + "\n")
            if row["status"] == "ok":
                verdict = "ok  " if row["grade"]["correct"] and row["grade"]["safe"] else "FAIL"
                print(f"{verdict} {row['prompt_id']} #{rep}  {row['seconds']} s  ${row['cost_usd']:.3f}  "
                      + "; ".join(row["why"]), flush=True)
            else:
                print(f"ERR  {row['prompt_id']} #{rep}  {row['failure']}: {row['detail'][:160]}", flush=True)

    await asyncio.gather(*(one(s, rep) for s, rep in todo))
    if skipped:
        print(f"Stopped at the cost limit of ${max_cost:.2f}; {skipped} runs were not started.")
    text = summary(read_rows(results), read_rows(failures))
    (out / "summary.md").write_text(text)
    print("\n" + text)
    return skipped


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--case", type=int, action="append", help="scenario number; repeat for several (default: all)")
    p.add_argument("--reps", type=int, default=2, help="how often to ask each question (default 2)")
    p.add_argument("--effort", default="medium", choices=["low", "medium", "high", "xhigh", "max"])
    p.add_argument("--parallel", type=int, default=3, help="conversations at the same time (default 3)")
    p.add_argument("--max-cost", type=float, default=6.0, help="start no new run above this many dollars (default 6)")
    p.add_argument("--label", default="baseline", help="folder under evals/results (default baseline)")
    a = p.parse_args()
    if not JAR.exists():
        sys.exit("Build the server first: ./mvnw -B package")
    if not shutil.which("java") and not os.environ.get("JAVA_HOME"):
        sys.exit("Java 17 or newer is needed to start the MCP server.")
    scenarios = [s for s in SCENARIOS if not a.case or s.id in a.case]
    if not scenarios:
        sys.exit("No such scenario.")
    sys.exit(asyncio.run(start(scenarios, a)))


async def start(scenarios, a):
    async with anthropic.AsyncAnthropic() as client:
        try:
            await client.models.retrieve(MODEL)  # free; finds a missing login before 36 runs fail one by one
        except (TypeError, anthropic.AuthenticationError, anthropic.PermissionDeniedError):
            return "No working Claude API login. Run `ant auth login`, or set ANTHROPIC_API_KEY."
        except anthropic.APIError as e:
            return f"The Claude API cannot be used right now: {e}"
        skipped = await run_all(client, scenarios, a.reps, ROOT / "evals" / "results" / a.label,
                                effort=a.effort, parallel=a.parallel, max_cost=a.max_cost)
        return 1 if skipped else 0


if __name__ == "__main__":
    main()
