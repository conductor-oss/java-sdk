#!/usr/bin/env python3
"""A Conductor worker in Python, for the pull request review example: it lints a diff.

    CONDUCTOR_SERVER_URL=http://localhost:8080/api python3 native-examples/workers/linter_worker.py

It polls the server for run_linter tasks, as a worker in any language does:

  input    {"diff": "<a unified diff>"}
  output   {"findings": [{"file": "...", "line": 21, "message": "..."}]}

Standard library only, so there is nothing to install. A real worker would use the Conductor Python SDK.
"""
import json
import os
import re
import time
import urllib.request

SERVER = os.environ.get("CONDUCTOR_SERVER_URL", "http://localhost:8080/api").rstrip("/")
TASK = "run_linter"
WORKER = "python-linter"

# the dummy rules: what to look for in an added line, and what to say about it
RULES = [
    (re.compile(r"System\.out"), "Use a logger, not System.out"),
    (re.compile(r"\bTODO\b"), "Unfinished work: TODO"),
    (re.compile(r".{121,}"), "Line longer than 120 characters"),
]


def lint(diff):
    """Checks the lines the diff adds, with their line numbers in the new file."""
    findings, file, line = [], None, 0
    for text in diff.splitlines():
        hunk = re.match(r"@@ -\S+ \+(\d+)", text)
        if text.startswith("+++ "):
            file = text[4:].removeprefix("b/")
        elif hunk:
            line = int(hunk.group(1))
        elif text.startswith("+"):
            findings += [{"file": file, "line": line, "message": message}
                         for rule, message in RULES if rule.search(text[1:])]
            line += 1
        elif text.startswith(" "):
            line += 1
    return {"findings": findings}


def call(path, body=None):
    """GET, or POST when there is a body; the answer as bytes, empty when there is none."""
    request = urllib.request.Request(SERVER + path, headers={"Content-Type": "application/json"},
                                     data=None if body is None else json.dumps(body).encode())
    with urllib.request.urlopen(request, timeout=10) as response:
        return response.read()


def main():
    print(f"{WORKER} polling {SERVER} for {TASK}", flush=True)
    while True:
        try:
            polled = call(f"/tasks/poll/{TASK}?workerid={WORKER}")
            if not polled:  # nothing to do yet
                time.sleep(0.5)
                continue
            task = json.loads(polled)
            result = {"taskId": task["taskId"], "workflowInstanceId": task["workflowInstanceId"], "workerId": WORKER}
            try:
                result.update(status="COMPLETED", outputData=lint(task["inputData"]["diff"]))
            except Exception as e:
                result.update(status="FAILED", reasonForIncompletion=repr(e))
            call("/tasks", result)
            print(f"{task['taskId']}: {result['status']}", flush=True)
        except OSError as e:  # the server is down or restarting
            print(f"waiting for the server: {e}", flush=True)
            time.sleep(2)


if __name__ == "__main__":
    main()
