#!/usr/bin/env python3
"""A local stand-in for an MCP server, A2A agents, a chat model and a small HTTP API, for the
examples and the kitchensink.

    python3 stubs/ai_stub.py 8765

  POST /mcp                          MCP JSON-RPC: tools/list, tools/call (get_weather, add)
  GET  /.well-known/agent-card.json  A2A agent card pointing at /a2a
  POST /a2a, /a2a/<name>             A2A JSON-RPC: message/send, tasks/get, tasks/cancel; an agent at
                                     /a2a/<name> says its name in its replies
  POST /v1/chat/completions          OpenAI-compatible chat, for the server's LiteLLM provider
                                     (conductor.ai.litellm.baseURL=http://localhost:8765):
                                     model support-router answers a ticket with a routing decision
                                     as JSON, by keywords; support-writer drafts a customer reply;
                                     planner answers the agent harness's next step as JSON;
                                     tool-caller asks for the tools it is offered whose names the
                                     question mentions, then answers from their results;
                                     chat answers by the conversation so far (it remembers a name);
                                     research-planner splits a topic into questions (JSON),
                                     researcher answers one; drafter drafts, and with feedback
                                     revises, judge reviews a draft (JSON); moderator screens a
                                     request (JSON); rag-answerer answers from the context it is
                                     given, citing it; helpdesk answers with contact details;
                                     coder writes a Java file (the first time with a missing
                                     semicolon), then compiles, fixes, runs, commits and pushes
                                     through the tools it is offered, as their results say;
                                     coordinator splits a diff into review groups (JSON), reviewer
                                     reviews the group named in "Group: <name>" (JSON; the tests
                                     group times out every other call, the docs group always),
                                     summary_writer writes the comment from what it is sent;
                                     flaky always fails (HTTP 500);
                                     any other model summarizes what it was sent
  POST /api/embed                    Ollama-compatible embeddings, for the server's Ollama provider
                                     (conductor.ai.ollama.baseURL): a 256-dimension bag of words, so
                                     texts sharing words are near each other
  GET  /orders/<id>                  an order, as JSON (the HTTP example)
  POST /shipments                    creates a shipment for the order in the body; echoes the
                                     X-Request-Id header
  POST /claims/assess                assesses the insurance claim in the body, {"id", "amount"}: covered,
                                     a 500 deductible and the approved amount (the insurance claim example)
  POST /claims/settle                pays the claim in the body; needs an Idempotency-Key header, and a
                                     repeated key returns the first settlement instead of paying again.
                                     Both claim endpoints answer 400 when id, amount or the header is missing
  POST /flights, /hotels             books one for the trip in the body; answers its id (the
                                     travel booking saga)
  POST /cars                         always fails (HTTP 500), so the saga cancels the rest
  DELETE /flights/<id>, /hotels/<id>, /cars/<id>
                                     cancels a booking; cancelling a hotel of a trip whose id holds
                                     "fail-cancel" always fails (HTTP 503)
  GET  /diff/<id>                    a pull request's diff, as JSON (the pull request review)
  POST /comment                      posts the review comment in "text"; answers its id, or HTTP 400
                                     without a text

The on-call incident responder's systems (Loki, Prometheus, GitHub, PagerDuty, Slack and model
sre-diagnoser) are in incident_stubs.py, next to this file, which lists their routes. The invoice
processing example's model (invoice-extractor) and ERP (/erp/po, /erp/payments) are in
invoice_stubs.py.

A message is answered at once with an agent message, unless its text holds a marker:

  [slow N] a task that is "working" for N seconds (6 if no N), then completed. When the request
           asks for push notifications, the stub calls the given URL back once it is done, with
           the token as a Bearer header, as an A2A agent does
  [ask]    a task that asks for input ("input-required"); a message to that task completes it
  [fail]   a task that failed
  [data]   a completed task whose artifact holds a data part (structured output)

A message in a known context gets the number of its turn; an Authorization header is echoed.

Standard library only. Not a real MCP or A2A implementation: just enough of each protocol for
Conductor's LIST_MCP_TOOLS, CALL_MCP_TOOL and AGENT tasks.
"""
import hashlib
import json
import re
import sys
import time
import urllib.request
import threading
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

try:  # the incident responder's systems, when incident_stubs.py is next to this file
    from incident_stubs import diagnose, incident_get, incident_write
except ImportError:  # copied on its own, as the harness's container does
    def diagnose(evidence):
        return f"In short: {evidence.strip()[:120]}"

    def incident_get(path):
        return None

    def incident_write(method, path, req):
        return None

try:  # the invoice processing example's model and ERP, when invoice_stubs.py is next to this file
    from invoice_stubs import extract_invoice, invoice_get, invoice_post
except ImportError:
    def extract_invoice(prompt):
        return f"In short: {prompt.strip()[:120]}"

    def invoice_get(path):
        return None

    def invoice_post(path, req, headers):
        return None



PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 8765

TOOLS = [
    {"name": "get_weather", "description": "Current weather for a city",
     "inputSchema": {"type": "object", "properties": {"city": {"type": "string"}}, "required": ["city"]}},
    {"name": "add", "description": "Adds two numbers",
     "inputSchema": {"type": "object", "properties": {"a": {"type": "number"}, "b": {"type": "number"}}}},
]


def mcp(req):
    method, params = req.get("method"), req.get("params") or {}
    if method == "tools/list":
        return {"tools": TOOLS}
    if method == "tools/call":
        name, args = params.get("name"), params.get("arguments") or {}
        if name == "get_weather":
            text = f"Sunny and 18C in {args.get('city', 'somewhere')}"
        elif name == "add":
            text = str(args.get("a", 0) + args.get("b", 0))
        else:
            return {"content": [{"type": "text", "text": f"unknown tool {name}"}], "isError": True}
        return {"content": [{"type": "text", "text": text}], "isError": False}
    if method == "initialize":
        return {"protocolVersion": "2025-03-26", "capabilities": {"tools": {}},
                "serverInfo": {"name": "kitchensink-stub", "version": "1"}}
    return None


TASKS = {}     # task id -> task
TURNS = {}     # context id -> messages seen
LOCK = threading.Lock()


def text_part(text):
    return {"kind": "text", "text": text}


def task(context, state, *, message=None, artifacts=None):
    t = {"kind": "task", "id": str(uuid.uuid4()), "contextId": context, "status": {"state": state}}
    if message:
        t["status"]["message"] = {"kind": "message", "role": "agent", "messageId": str(uuid.uuid4()),
                                  "parts": [text_part(message)]}
    if artifacts:
        t["artifacts"] = artifacts
    TASKS[t["id"]] = t
    return t


def finish_if_due(t):
    if t["status"]["state"] == "working" and time.time() >= t.get("_due", 0):
        t["status"] = {"state": "completed"}
        t["artifacts"] = [{"artifactId": "report", "parts": [text_part(f"Done: {t['_result']}")]}]


def push_when_done(task_id, push):
    """Tells the caller the task changed, as an A2A agent's push notification does."""
    with LOCK:
        t = TASKS[task_id]
        finish_if_due(t)
        body = json.dumps({k: v for k, v in t.items() if not k.startswith("_")}).encode()
    request = urllib.request.Request(push["url"], data=body, method="POST", headers={
        "Content-Type": "application/json", "Authorization": f"Bearer {push.get('token', '')}"})
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            sys.stderr.write(f"ai_stub: pushed {task_id}: {response.status}\n")
    except Exception as e:
        sys.stderr.write(f"ai_stub: push for {task_id} failed: {e}\n")


ROUTES = [
    ("billing", ("refund", "charge", "invoice", "billing", "payment", "paid")),
    ("technical", ("error", "crash", "login", "password", "bug", "app")),
    ("shipping", ("delivery", "shipping", "package", "tracking", "arrive")),
]


def text_of(content):
    if isinstance(content, list):
        return " ".join(p.get("text", "") for p in content if isinstance(p, dict))
    return content or ""


def plan(prompt):
    """The agent harness's planner: one step at a time, decided by what has been observed so far.
    A real model decides freely; this one follows a script so that a run is repeatable."""
    found = re.search(r"\bin ([A-Z][a-z]+)", prompt)
    city = found.group(1) if found else "Paris"
    if "tool get_weather:" not in prompt:
        return {"action": "tool", "tool": "get_weather", "args": {"city": city}}
    if "delegated:" not in prompt:
        return {"action": "delegate", "task": f"[slow 4] Find three museums in {city} open tomorrow"}
    if "tool add:" not in prompt:
        return {"action": "tool", "tool": "add", "args": {"a": 12, "b": 18}}
    if "person answered:" not in prompt:
        return {"action": "ask_human", "question": f"Book two museum tickets in {city} for 30 EUR?"}
    seen = prompt.split("Observations:", 1)[-1].strip().splitlines()
    seen = [line.strip() for line in seen if line.strip() and not line.strip().startswith("Formatting instruction")]
    return {"action": "finish", "answer": f"Plan for {city}: " + "; ".join(seen)}


SHIPMENTS = []
SETTLEMENTS = {}  # Idempotency-Key -> the settlement made for it
DEDUCTIBLE = 500


def claim_problems(claim):
    """What is wrong with a claim sent to /claims/assess or /claims/settle: empty when nothing is."""
    if not isinstance(claim, dict):
        return ["the body is not a JSON object"]
    problems = []
    if not claim.get("id"):
        problems.append("id is missing")
    amount = claim.get("amount")
    if amount is None:
        problems.append("amount is missing")
    elif isinstance(amount, bool) or not isinstance(amount, (int, float)):
        problems.append("amount is not a number")
    return problems
BOOKINGS = {}  # booking id -> trip id
BUREAU_REQUESTS = {}
BUREAU_FAILED_REQUESTS = 2


def loan_check(path, req):
    if path.startswith("/loan/credit"):
        application = req.get("applicationId")
        with LOCK:
            requests = BUREAU_REQUESTS[application] = BUREAU_REQUESTS.get(application, 0) + 1
        if requests <= BUREAU_FAILED_REQUESTS:
            return 500, {"error": f"credit bureau failed (request {requests})"}
        digits = re.sub(r"\D", "", str(req.get("ssn") or ""))
        return 200, {"score": int(digits[-3:] or 0)}
    if path.startswith("/loan/fraud"):
        return 200, {"risk": "high" if (req.get("amount") or 0) > 500000 else "low"}
    if path.startswith("/loan/sanctions"):
        return 200, {"hit": str(req.get("name") or "").lower().startswith("mallory")}
    if path.startswith("/loan/income"):
        employer = req.get("employer") or ""
        return 200, {"employer": employer, "verified": bool(employer), "annualIncome": 84000 if employer else 0}
    return None

# The pull request review: one diff, with a file for each review group
DIFF = """\
diff --git a/src/main/java/shop/Login.java b/src/main/java/shop/Login.java
--- a/src/main/java/shop/Login.java
+++ b/src/main/java/shop/Login.java
@@ -10,2 +10,3 @@
     User find(String name) {
+        String sql = "SELECT * FROM users WHERE name = '" + name + "'";
         return db.query(sql);
diff --git a/src/main/java/shop/Cart.java b/src/main/java/shop/Cart.java
--- a/src/main/java/shop/Cart.java
+++ b/src/main/java/shop/Cart.java
@@ -20,2 +20,4 @@
     int total() {
+        System.out.println("total " + items);
+        // TODO: apply discounts
         return sum(items);
diff --git a/src/test/java/shop/LoginTest.java b/src/test/java/shop/LoginTest.java
--- a/src/test/java/shop/LoginTest.java
+++ b/src/test/java/shop/LoginTest.java
@@ -5,2 +5,3 @@
     @Test
+    @Disabled
     void findsTheUser() {
diff --git a/docs/login.md b/docs/login.md
--- a/docs/login.md
+++ b/docs/login.md
@@ -1,1 +1,2 @@
 # Login
+Users log in with a name.
"""

# review group -> what its reviewer finds; the linter worker reports the System.out.println too
FINDINGS = {
    "security": [{"file": "src/main/java/shop/Login.java", "line": 11, "message": "SQL built from user input: use a parameter"}],
    "style": [{"file": "src/main/java/shop/Cart.java", "line": 21, "message": "Use a logger, not System.out"}],
    "tests": [{"file": "src/test/java/shop/LoginTest.java", "line": 6, "message": "The login test is disabled"}],
}
REVIEWS = {}  # review group -> times asked


def review_groups(diff):
    """The coordinator's answer: the files of the diff, by what their reviewer should look at."""
    groups = {}
    for file in re.findall(r"\+\+\+ b/([\w./-]+)", diff):
        name = ("docs" if file.endswith(".md") else "tests" if "/test/" in file
                else "security" if "Login" in file else "style")
        groups.setdefault(name, []).append(file)
    return {"groups": [{"name": name, "files": files} for name, files in groups.items()]}


def review(prompt):
    """A reviewer's answer. It times out for the tests group on every other call, so that its retry
    succeeds, and for the docs group on every call, so that it ends up skipped."""
    named = re.search(r"Group:\s*(\w+)", prompt)
    group = named.group(1) if named else "unknown"
    with LOCK:
        REVIEWS[group] = REVIEWS.get(group, 0) + 1
        asked = REVIEWS[group]
    if group == "docs" or (group == "tests" and asked % 2 == 1):
        raise TimeoutError(f"the reviewer of {group} timed out")
    return {"group": group, "findings": FINDINGS.get(group, [])}


def tool_calls(req, messages):
    """The tool-caller: on a question, calls the tools it is offered whose names it mentions (an
    order number fills an id); with the tools' results, answers from them."""
    results = [m for m in messages if m.get("role") == "tool"]
    if results:
        found = []
        for m in results:
            try:
                out = json.loads(text_of(m.get("content")) or "{}")
            except ValueError:
                out = text_of(m.get("content"))
            if isinstance(out, dict):
                out = out["result"] if "result" in out else ", ".join(f"{k} {v}" for k, v in out.items())
            found.append(out)
        return None, "Here is what I found: " + "; ".join(str(f) for f in found) + "."
    question = " ".join(text_of(m.get("content")) for m in messages if m.get("role") == "user").lower()
    number = re.search(r"\d+", question)
    calls = []
    for tool in req.get("tools") or []:
        fn = tool.get("function") or {}
        words = [w for w in (fn.get("name") or "").split("_") if len(w) > 3 and not re.match(r"ex\d+", w)]
        if not any(w in question for w in words):
            continue
        args = {}
        for prop in ((fn.get("parameters") or {}).get("properties") or {}):
            if "id" in prop.lower() and number:
                args[prop] = number.group(0)
            else:
                args[prop] = question
        calls.append({"id": f"call_{len(calls) + 1}", "type": "function",
                      "function": {"name": fn.get("name"), "arguments": json.dumps(args)}})
    return (calls or None), (None if calls else "I can only help with orders.")


FIRST_DRAFT = """public class Reverse {
    static String reverse(String s) {
        return new StringBuilder(s).reverse().toString()
    }

    public static void main(String[] args) {
        System.out.println(reverse("conductor"));
    }
}
"""


def coding(req, messages):
    """The coder: writes a file, then follows the results of the tools it calls. Returns the tool
    calls to make, or the text to answer with."""
    offered = [(t.get("function") or {}).get("name") or "" for t in req.get("tools") or []]

    def tool(suffix):
        return next((n for n in offered if n.endswith(suffix)), suffix)

    def call(name, args):
        return [{"id": "call_" + uuid.uuid4().hex[:8], "type": "function",
                 "function": {"name": name, "arguments": json.dumps(args)}}], None

    users = [text_of(m.get("content")) for m in messages if m.get("role") == "user"]
    saved = next((re.search(r"Saved (\S+?)\.(?:\s|$)", u) for u in reversed(users) if u.startswith("Saved")), None)
    file = saved.group(1) if saved else "Reverse.java"
    branch = next((b.group(1) for u in reversed(users) for b in [re.search(r"branch (\S+?)\.?$", u.strip())] if b), "main")
    # after a tool result the server adds a user turn asking the model to go on; it says nothing new
    said = [m for m in messages if not (m.get("role") == "user" and text_of(m.get("content")).startswith("Please continue"))]
    last = said[-1] if said else {}
    if last.get("role") == "tool":
        try:
            out = json.loads(text_of(last.get("content")) or "{}")
        except ValueError:
            out = {}
        step, ok = out.get("tool"), out.get("ok")
        if step in ("compile", "run") and not ok:
            fixed = FIRST_DRAFT.replace(".toString()\n", ".toString();\n")
            return None, f"The build said: {out.get('output')}. Fixed:\n```java\n{fixed}```"
        if step == "compile":
            return call(tool("_run"), {"file": file})
        if step == "run":
            return call(tool("git_commit"), {"message": "Add Reverse.reverse"})
        if step == "commit":
            return call(tool("git_push"), {"branch": branch})
        return None, f"Done: {out.get('output')}."
    if last.get("role") == "user" and text_of(last.get("content")).startswith("Saved"):
        return call(tool("compile"), {"file": file})
    return None, f"Here is a first version:\n```java\n{FIRST_DRAFT}```"


def converse(messages):
    """The chat model: answers the last message, knowing the conversation before it."""
    users = [text_of(m.get("content")) for m in messages if m.get("role") == "user"]
    last = users[-1] if users else ""
    name = None
    for u in users:
        said = re.search(r"(?i:my name is|i'm|i am) ([A-Z][a-z]+)", u)
        if said:
            name = said.group(1)
    if re.search(r"what'?s my name|who am i", last.lower()):
        return f"Your name is {name}." if name else "You have not told me your name."
    if re.search(r"(?i:my name is|i'm|i am) [A-Z]", last):
        return f"Nice to meet you, {name}."
    return f"You asked: {last} (message {len(users)} of our conversation)."


def answer_from_context(text):
    """The RAG answerer: answers with the first document of the context, citing its id."""
    doc = re.search(r"\[([^\]]+)\] ([^\n]+)", text)
    return f"According to [{doc.group(1)}]: {doc.group(2)}" if doc else "The context does not say."


def chat(req):
    """An OpenAI chat completion: a stand-in model that routes support tickets or drafts replies."""
    messages = req.get("messages") or []
    user = " ".join(text_of(m.get("content")) for m in messages if m.get("role") == "user")
    model = req.get("model") or ""
    if model == "flaky":
        return None
    if model == "tool-caller":
        calls, content = tool_calls(req, messages)
        if calls:
            return {"id": "chatcmpl-" + uuid.uuid4().hex[:12], "object": "chat.completion", "model": model,
                    "choices": [{"index": 0, "message": {"role": "assistant", "content": None, "tool_calls": calls},
                                 "finish_reason": "tool_calls"}],
                    "usage": {"prompt_tokens": len(user.split()), "completion_tokens": 10, "total_tokens": len(user.split()) + 10}}
    elif model == "coder":
        calls, content = coding(req, messages)
        if calls:
            return {"id": "chatcmpl-" + uuid.uuid4().hex[:12], "object": "chat.completion", "model": model,
                    "choices": [{"index": 0, "message": {"role": "assistant", "content": None, "tool_calls": calls},
                                 "finish_reason": "tool_calls"}],
                    "usage": {"prompt_tokens": len(user.split()), "completion_tokens": 10, "total_tokens": len(user.split()) + 10}}
    elif model == "chat":
        content = converse(messages)
    elif model == "research-planner":
        asked = re.split(r"\s*Formatting instruction:", user)[0]  # the server's JSON instruction follows
        named = re.search(r"Topic:\s*([^\n]+?)\s*(?:\n|$)", asked)
        topic = named.group(1).strip() if named else "the topic"
        content = json.dumps({"questions": [f"What is {topic}?", f"How is {topic} used?", f"What are the risks of {topic}?"]})
    elif model == "researcher":
        content = f"Finding: {user.strip()}"
    elif model == "drafter":
        content = ("Durable workflows survive crashes because every step is recorded. Sources: Conductor docs."
                   if "feedback:" in user.lower() else "Durable workflows survive crashes because every step is recorded.")
    elif model == "judge":
        approved = "sources:" in user.lower()
        content = json.dumps({"approved": approved, "feedback": "" if approved else "Cite your sources."})
    elif model == "moderator":
        bad = next((w for w in ("password", "credentials", "hack") if w in user.lower()), None)
        content = json.dumps({"allowed": bad is None, "reason": f"it asks about {bad}" if bad else ""})
    elif model == "rag-answerer":
        content = answer_from_context(user)
    elif model == "helpdesk":
        content = "Write to help@example.com or call +1 555 0100, any weekday."
    elif model == "underwriter":
        content = f"Underwriting memo. {' '.join(user.split())} Nothing here blocks the loan."
    elif model == "sre-diagnoser":
        content = diagnose(user)
    elif model == "invoice-extractor":
        content = extract_invoice(user)
    elif "router" in model:
        lowered = user.lower()
        team = next((t for t, words in ROUTES if any(w in lowered for w in words)), "human")
        word = next((w for t, words in ROUTES if t == team for w in words if w in lowered), None)
        reason = f"the ticket mentions '{word}'" if word else "the ticket fits no team"
        content = json.dumps({"team": team, "reason": reason, "urgent": "urgent" in lowered or "asap" in lowered})
    elif "planner" in model:
        content = json.dumps(plan(user))
    elif "support-writer" in model:
        content = f"Dear customer, thank you for reaching out. {user.strip()} Kind regards, Support"
    elif model == "coordinator":
        content = json.dumps(review_groups(user))
    elif model == "reviewer":
        content = json.dumps(review(user))
    elif model == "summary_writer":
        content = f"## Review summary\n\n{user.strip()}"
    else:
        content = f"In short: {user.strip()[:120]}"
    return {"id": "chatcmpl-" + uuid.uuid4().hex[:12], "object": "chat.completion", "model": req.get("model"),
            "choices": [{"index": 0, "message": {"role": "assistant", "content": content}, "finish_reason": "stop"}],
            "usage": {"prompt_tokens": len(user.split()), "completion_tokens": len(content.split()),
                      "total_tokens": len(user.split()) + len(content.split())}}


STOP_WORDS = {"the", "are", "and", "for", "with", "within", "how", "what", "when", "does", "long", "take",
              "can", "you", "your", "our", "its", "into", "from", "this", "that", "has", "have", "will"}


def embed(req):
    """Ollama /api/embed: one 256-dimension bag-of-words vector per input, normalized; common words
    are left out, so texts sharing words that matter are near each other."""
    inputs = req.get("input")
    inputs = inputs if isinstance(inputs, list) else [inputs or req.get("prompt") or ""]
    vectors = []
    for text in inputs:
        v = [0.0] * 256
        for word in re.findall(r"[a-z0-9]+", str(text).lower()):
            if len(word) > 2 and word not in STOP_WORDS:
                v[int(hashlib.md5(word.encode()).hexdigest(), 16) % 256] += 1.0
        norm = sum(x * x for x in v) ** 0.5 or 1.0
        vectors.append([x / norm for x in v])
    return {"model": req.get("model"), "embeddings": vectors}


def a2a(req, headers, agent=None):
    method, params = req.get("method"), req.get("params") or {}
    with LOCK:
        if method == "tasks/get":
            t = TASKS.get(params.get("id"))
            if t:
                finish_if_due(t)
            return {k: v for k, v in t.items() if not k.startswith("_")} if t else None
        if method == "tasks/cancel":
            t = TASKS.get(params.get("id"))
            if t:
                t["status"] = {"state": "canceled"}
            return t
        if method != "message/send":
            return None
        message = params.get("message") or {}
        text = " ".join(p.get("text", "") for p in message.get("parts", []) if p.get("kind") == "text").strip()
        known = message.get("contextId") in TURNS
        context = message.get("contextId") or str(uuid.uuid4())
        TURNS[context] = TURNS.get(context, 0) + 1
        waiting = TASKS.get(message.get("taskId") or "")
        if waiting and waiting["status"]["state"] == "input-required":
            waiting["status"] = {"state": "completed"}
            waiting["artifacts"] = [{"artifactId": "answer", "parts": [text_part(f"Done, as you said: {text}")]}]
            return waiting
        slow = re.search(r"\[slow(?: (\d+))?\]", text)
        if slow:
            t = task(context, "working")
            t["_due"] = time.time() + int(slow.group(1) or 6)
            t["_result"] = re.sub(r"\[slow[^]]*\]\s*", "", text)
            push = (params.get("configuration") or {}).get("pushNotificationConfig")
            if push:
                threading.Timer(t["_due"] - time.time() + 0.2, push_when_done, (t["id"], push)).start()
            return {k: v for k, v in t.items() if not k.startswith("_")}
        if "[ask]" in text:
            return task(context, "input-required", message="Refund to the card, or as store credit?")
        if "[fail]" in text:
            return task(context, "failed", message="The billing system is unreachable.")
        if "[data]" in text:
            return task(context, "completed", artifacts=[{"artifactId": "triage", "parts": [
                text_part("Priority high, for billing."), {"kind": "data", "data": {"priority": "high", "team": "billing"}}]}])
        reply = f"Agent reply: {text} has been reviewed."
        if agent:
            reply = f"{agent} agent: {text} - handled."
        if known:
            reply = f"Agent reply: {text} (turn {TURNS[context]} of this conversation)."
        if headers.get("Authorization"):
            reply += f" Authorized as {headers['Authorization'].split()[-1]}."
        return {"kind": "message", "role": "agent", "messageId": str(uuid.uuid4()), "contextId": context,
                "parts": [text_part(reply)]}


class Handler(BaseHTTPRequestHandler):
    def _send(self, status, body, headers=None):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        for name, value in (headers or {}).items():
            self.send_header(name, value)
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        answer = incident_get(self.path) or invoice_get(self.path)
        if answer:
            self._send(*answer)
        elif self.path.startswith("/.well-known/agent"):
            self._send(200, {"name": "kitchensink-agent", "description": "Stub support agent",
                             # as the caller reached this stub: localhost, or its name on a Docker network
                             "url": f"http://{self.headers.get('Host') or f'localhost:{PORT}'}/a2a", "version": "1.0.0",
                             "protocolVersion": "0.3.0", "capabilities": {"streaming": False},
                             "defaultInputModes": ["text"], "defaultOutputModes": ["text"], "skills": []})
        elif self.path.startswith("/orders/"):
            order = self.path[len("/orders/"):].strip("/")
            self._send(200, {"id": order, "customer": "ana", "status": "paid", "total": 42.5,
                             "items": [{"sku": "mug", "qty": 2}, {"sku": "tea", "qty": 1}]})
        elif self.path.startswith("/diff/"):
            diff_id = self.path[len("/diff/"):].strip("/")
            self._send(200, {"id": diff_id, "content": DIFF})
        else:
            self._send(404, {"error": "not found"})

    def body(self):
        """The request body, sent with a Content-Length or in chunks (as the Ollama client sends it)."""
        if "chunked" in (self.headers.get("Transfer-Encoding") or "").lower():
            data = b""
            while True:
                size = int(self.rfile.readline().split(b";")[0].strip() or b"0", 16)
                if size == 0:
                    self.rfile.readline()  # the empty line after the last chunk
                    return data
                data += self.rfile.read(size)
                self.rfile.readline()  # the line end after a chunk
        return self.rfile.read(int(self.headers.get("Content-Length", 0)))

    def do_POST(self):
        req = json.loads(self.body() or b"{}")
        answer = incident_write("POST", self.path, req) or invoice_post(self.path, req, self.headers)
        if answer:
            self._send(*answer)
            return
        if self.path.startswith("/v1/chat/completions"):
            try:
                answer = chat(req)
            except TimeoutError as e:
                # not a 5xx: the server's model client repeats those itself, so the execution would show
                # no retry. Retry-After keeps its HTTP library from repeating a 408 as well
                self._send(408, {"error": {"message": str(e), "type": "timeout"}}, {"Retry-After": "1"})
                return
            if answer is None:
                self._send(500, {"error": {"message": "the model is unavailable", "type": "server_error"}})
            else:
                self._send(200, answer)
            return
        if self.path.startswith("/api/embed"):
            self._send(200, embed(req))
            return
        if self.path.startswith("/shipments"):
            with LOCK:
                SHIPMENTS.append(req)
                number = len(SHIPMENTS)
            self._send(201, {"shipmentId": f"S-{number}", "orderId": req.get("orderId"), "carrier": "dhl",
                             "requestId": self.headers.get("X-Request-Id")})
            return
        if self.path.startswith("/claims/assess"):
            problems = claim_problems(req)
            if problems:
                self._send(400, {"error": "; ".join(problems)})
                return
            self._send(200, {"claimId": req["id"], "covered": True, "deductible": DEDUCTIBLE,
                             "approvedAmount": max(req["amount"] - DEDUCTIBLE, 0)})
            return
        if self.path.startswith("/claims/settle"):
            key = self.headers.get("Idempotency-Key")
            problems = claim_problems(req) + ([] if key else ["the Idempotency-Key header is missing"])
            if problems:
                self._send(400, {"error": "; ".join(problems)})
                return
            with LOCK:
                settlement = SETTLEMENTS.get(key)
                repeated = settlement is not None
                if not repeated:
                    settlement = {"id": f"SET-{len(SETTLEMENTS) + 1}", "claimId": req["id"],
                                  "amount": max(req["amount"] - DEDUCTIBLE, 0)}
                    SETTLEMENTS[key] = settlement
            self._send(200 if repeated else 201, settlement)
            return
        if self.path.startswith("/cars"):
            self._send(500, {"error": "car rental API is down"})
            return
        for kind, prefix in (("flights", "F"), ("hotels", "H")):
            if self.path.startswith("/" + kind):
                with LOCK:
                    booking = f"{prefix}-{len(BOOKINGS) + 1}"
                    BOOKINGS[booking] = req.get("tripId") or ""
                self._send(201, {"id": booking, "tripId": req.get("tripId")})
                return
        check = loan_check(self.path, req)
        if check:
            self._send(*check)
            return
        if self.path == "/comment":
            if not req.get("text"):
                self._send(400, {"error": "text is required"})
                return
            self._send(201, {"commentId": str(uuid.uuid4()), "text": req.get("text")})
            return
        agent = None
        if self.path.startswith("/a2a/"):
            agent = self.path[len("/a2a/"):].strip("/") or None
        result = mcp(req) if self.path.startswith("/mcp") else a2a(req, self.headers, agent) if self.path.startswith("/a2a") else None
        if result is None:
            self._send(200, {"jsonrpc": "2.0", "id": req.get("id"), "error": {"code": -32601, "message": "method not found"}})
        else:
            self._send(200, {"jsonrpc": "2.0", "id": req.get("id"), "result": result})

    def do_DELETE(self):
        for kind in ("flights", "hotels", "cars"):
            if self.path.startswith(f"/{kind}/"):
                booking = self.path[len(f"/{kind}/"):].strip("/")
                if kind == "hotels" and "fail-cancel" in BOOKINGS.get(booking, ""):
                    self._send(503, {"error": "hotel system unavailable"})
                else:
                    self._send(200, {"cancelled": booking})
                return
        self._send(404, {"error": "not found"})
    def do_PUT(self):
        answer = incident_write("PUT", self.path, json.loads(self.body() or b"{}"))
        self._send(*(answer or (404, {"error": "not found"})))

    def log_message(self, fmt, *args):
        sys.stderr.write("ai_stub: " + fmt % args + "\n")


if __name__ == "__main__":
    print(f"ai_stub listening on {PORT}", flush=True)
    ThreadingHTTPServer(("0.0.0.0", PORT), Handler).serve_forever()
