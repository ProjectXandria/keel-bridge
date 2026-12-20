#!/usr/bin/env python3
"""One-command test runner: starts the mock bridge on an ephemeral
port, runs the Python unittest suite and (if node is present) the JS
node:test suite against it, prints counts, exits nonzero on failure.

    python3 tests/run_tests.py
"""
import os
import shutil
import socket
import subprocess
import sys
import time
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def wait_ready(base, token, timeout=10.0):
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            req = urllib.request.Request(
                base + "/ping", headers={"X-Bridge-Token": token})
            with urllib.request.urlopen(req, timeout=2) as resp:
                if resp.status == 200:
                    return True
        except Exception:
            time.sleep(0.1)
    return False


def main():
    port = free_port()
    base = f"http://127.0.0.1:{port}"
    token = "test-token"
    env = dict(os.environ, BRIDGE_URL=base, BRIDGE_TOKEN=token)

    mock = subprocess.Popen(
        [sys.executable, os.path.join(ROOT, "mock", "mock_bridge.py"),
         "--port", str(port)],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    failures = 0
    try:
        if not wait_ready(base, token):
            print("FAIL: mock bridge did not come up on", base)
            return 1
        print(f"mock bridge up at {base}")

        print("\n== Python SDK tests (unittest) ==")
        py = subprocess.run(
            [sys.executable, "-m", "unittest", "discover",
             "-s", os.path.join(ROOT, "tests"),
             "-p", "test_*.py", "-v"],
            env=env, cwd=ROOT, capture_output=True, text=True)
        print(py.stdout)
        print(py.stderr)
        py_count = py.stderr.count(" ... ok") + py.stderr.count(" ... FAIL") \
            + py.stderr.count(" ... ERROR")
        print(f"python: {py_count} tests, exit {py.returncode}")
        failures += 0 if py.returncode == 0 else 1

        node = shutil.which("node")
        if node:
            print("\n== JS SDK tests (node --test) ==")
            js = subprocess.run(
                [node, "--test",
                 os.path.join(ROOT, "tests", "test_js_sdk.mjs")],
                env=env, cwd=ROOT, capture_output=True, text=True)
            print(js.stdout)
            print(js.stderr)
            js_pass = js_fail = "?"
            for line in js.stdout.splitlines():
                stripped = line.lstrip("#ℹ ").strip()
                if stripped.startswith("pass "):
                    js_pass = stripped.split()[-1]
                if stripped.startswith("fail "):
                    js_fail = stripped.split()[-1]
            print(f"js: pass={js_pass} fail={js_fail}, exit {js.returncode}")
            failures += 0 if js.returncode == 0 else 1
        else:
            print("\nnode not found: JS SDK tests skipped")
    finally:
        mock.terminate()
        try:
            mock.wait(timeout=5)
        except subprocess.TimeoutExpired:
            mock.kill()

    print("\nRESULT:", "ALL PASS" if failures == 0 else f"{failures} suite(s) FAILED")
    return 0 if failures == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
