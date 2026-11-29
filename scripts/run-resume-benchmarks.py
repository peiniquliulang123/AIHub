#!/usr/bin/env python3
"""Run the opt-in resume experiments; real model calls require --suite agent/all."""

import argparse
import json
import os
from pathlib import Path
import platform
import secrets
import shutil
import socket
import subprocess
import sys
import time
from datetime import datetime, timezone
from urllib.error import URLError
from urllib.request import urlopen


ROOT = Path(__file__).resolve().parents[1]


def read_env(path):
    values = {}
    if path.is_file():
        for line in path.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            if line.startswith("export "):
                line = line[7:]
            name, separator, value = line.partition("=")
            if separator:
                values[name.strip()] = value.strip().strip("\"'")
    return values


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT, text=True).strip()


def run(command, env, log):
    # Keys travel only through env, never command arguments or printed metadata.
    print("Running", " ".join(str(arg) for arg in command), flush=True)
    with log.open("w", encoding="utf-8") as output:
        completed = subprocess.run(command, cwd=ROOT, env=env, stdout=output,
                                   stderr=subprocess.STDOUT)
    if completed.returncode:
        raise RuntimeError(f"Command failed ({completed.returncode}); see {log}")


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def hardware():
    if sys.platform == "darwin":
        cpu = subprocess.check_output(["sysctl", "-n", "machdep.cpu.brand_string"], text=True).strip()
        memory = int(subprocess.check_output(["sysctl", "-n", "hw.memsize"], text=True).strip())
        return {"cpuModel": cpu, "physicalMemoryBytes": memory}
    return {"cpuModel": platform.processor() or "unavailable"}


def wait_healthy(process, port):
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError("Temporary gateway exited; inspect gateway.log")
        try:
            with urlopen(f"http://127.0.0.1:{port}/actuator/health", timeout=1) as response:
                if json.load(response).get("status") == "UP":
                    return
        except (URLError, TimeoutError, OSError):
            pass
        time.sleep(0.25)
    raise RuntimeError("Temporary gateway did not become healthy within 60 seconds")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--suite", choices=["local", "workflow", "cache", "agent", "all"],
                        default="local")
    parser.add_argument("--mvn", default=shutil.which("mvn"))
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--output-dir", type=Path, default=ROOT / "target/resume-benchmarks")
    parser.add_argument("--env-file", type=Path, default=ROOT / ".env")
    parser.add_argument("--model", default="qwen-plus")
    args = parser.parse_args()
    if not args.mvn:
        parser.error("Maven not found. Supply --mvn /absolute/path/to/mvn")
    output = args.output_dir.resolve()
    output.mkdir(parents=True, exist_ok=True)
    if (output / "environment.json").exists():
        parser.error("Output directory already contains an experiment; choose a fresh --output-dir")
    env = dict(os.environ)
    # Existing exported values take precedence over the optional local file.
    for name, value in read_env(args.env_file).items():
        if not env.get(name):
            env[name] = value
    suites = {
        "local": ["workflow", "cache"], "all": ["workflow", "cache", "agent"],
    }.get(args.suite, [args.suite])
    if "agent" in suites and not env.get("DASHSCOPE_API_KEY", "").strip():
        parser.error("DASHSCOPE_API_KEY is empty. Configure it locally; do not commit it.")
    metadata = {
        "startedAt": datetime.now(timezone.utc).isoformat(),
        "sourceCommit": git("rev-parse", "HEAD"),
        "workingTreeDirty": bool(git("status", "--porcelain")),
        "platform": platform.platform(), "machine": platform.machine(),
        "logicalCpus": os.cpu_count(), "python": platform.python_version(),
        **hardware(),
        "java": subprocess.run(["java", "-version"], capture_output=True, text=True)
                          .stderr.strip(),
        "suites": suites, "model": args.model if "agent" in suites else None,
        "results": {},
    }
    metadata.update(hardware())
    metadata.update(hardware())
    (output / "environment.json").write_text(json.dumps(metadata, indent=2) + "\n")
    maven = [args.mvn, *( ["-o"] if args.offline else []), "-B", "-ntp"]
    gateway = None
    gateway_log = None
    try:
        for suite in suites:
            result_path = output / f"{suite}.json"
            if result_path.exists():
                raise RuntimeError(f"Refusing to replace an existing experiment: {result_path}")
            if suite == "agent":
                run([*maven, "-pl", "aihub-gateway", "-DskipTests", "package"],
                    env, output / "gateway-build.log")
                port = free_port()
                env["AIHUB_API_KEY"] = secrets.token_urlsafe(24)
                env["AIHUB_GATEWAY_API_KEY"] = env["AIHUB_API_KEY"]
                gateway_log = (output / "gateway.log").open("w", encoding="utf-8")
                gateway = subprocess.Popen([
                    "java", "-jar", str(ROOT / "aihub-gateway/target/aihub-gateway-0.1.0-SNAPSHOT.jar"),
                    "--server.address=127.0.0.1", f"--server.port={port}",
                    "--aihub.gateway.usage.enabled=false",
                ], cwd=ROOT, env=env, stdout=gateway_log, stderr=subprocess.STDOUT)
                wait_healthy(gateway, port)
                properties = [
                    "-Daihub.eval.enabled=true", f"-Daihub.eval.gatewayUrl=http://127.0.0.1:{port}",
                    f"-Daihub.eval.model={args.model}", f"-Daihub.eval.output={result_path}",
                    f"-Daihub.eval.tasks={ROOT / 'docs/evaluation/agent-tasks.json'}",
                ]
                test_class = "RuntimeQualityEval"
            else:
                test_class = "WorkflowBenchmark" if suite == "workflow" else "RagCacheBenchmark"
                properties = [f"-Daihub.benchmark.output={result_path}",
                              f"-Daihub.benchmark.revision={metadata['sourceCommit']}"]
            run([*maven, "-pl", "aihub-rag", f"-Dtest={test_class}", *properties, "test"],
                env, output / f"{suite}.log")
            if not result_path.is_file():
                raise RuntimeError(f"Experiment produced no result: {result_path}")
            with result_path.open() as result:
                data = json.load(result)
            if not data:
                raise RuntimeError(f"Experiment produced an empty result: {result_path}")
            metadata["results"][suite] = result_path.name
            print(f"Saved {suite}: {result_path}", flush=True)
    finally:
        if gateway is not None:
            gateway.terminate()
            try:
                gateway.wait(timeout=10)
            except subprocess.TimeoutExpired:
                gateway.kill()
                gateway.wait()
        if gateway_log is not None:
            gateway_log.close()
        metadata["finishedAt"] = datetime.now(timezone.utc).isoformat()
        (output / "environment.json").write_text(json.dumps(metadata, indent=2) + "\n")


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, OSError, subprocess.CalledProcessError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
