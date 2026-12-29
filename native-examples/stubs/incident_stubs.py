#!/usr/bin/env python3
"""Stand-ins for the on-call incident responder example, imported by ai_stub.py.

The on-call incident responder's systems, each under its own prefix with the real API's paths and
response shapes, so an example points each base URL at http://localhost:8765/<prefix>. The data
tells one story: a deploy of the service 18 minutes ago shrank its database connection pool, and it
has been timing out since.

  GET  /loki/api/v1/query_range      Grafana Loki: the service's recent log lines, a stream per
                                     level; the LogQL selector picks the service and, optionally,
                                     the level ({service="checkout", level="error"}); line filters
                                     are ignored
  GET  /prometheus/api/v1/query      Prometheus: an instant vector for the PromQL query; a query
                                     about errors answers an error ratio, about latency or duration
                                     a p99 in seconds, anything else 1
  GET  /github/repos/<owner>/<repo>/deployments
                                     GitHub: the repo's deployments, newest first
  GET  /pagerduty/oncalls            PagerDuty: the escalation policy's chain, level 1 first
  POST /pagerduty/incidents          PagerDuty: triggers an incident, assigned as the body says
  PUT  /pagerduty/incidents/<id>     PagerDuty: reassigns (escalates), acknowledges or resolves it
  GET  /pagerduty/incidents/<id>     PagerDuty: the incident as it is now
  POST /slack/api/chat.postMessage   Slack: posts a message; ok false, channel_not_found, without
                                     a channel

Each page and Slack message is also printed to the stub's log, for the demo. Model sre-diagnoser
(POST /v1/chat/completions) diagnoses the incident from the evidence it is sent.

Standard library only. To drop them, delete this file and the lines in ai_stub.py that use it.
"""
import re
import sys
import threading
import time
import urllib.parse
import uuid

LOCK = threading.Lock()


DEPLOY_AGE = 18 * 60  # seconds since the bad deploy, at any moment the stub is asked
ONCALL = [  # the escalation policy's chain, level 1 first
    {"id": "PU7Q2KX", "name": "Maya Chen", "email": "maya.chen@example.com"},
    {"id": "PB4M9TR", "name": "Jordan Ruiz", "email": "jordan.ruiz@example.com"},
    {"id": "PZ1H6LD", "name": "Sam Okafor", "email": "sam.okafor@example.com"},
]
POLICY = {"id": "PEP42QZ", "type": "escalation_policy_reference", "summary": "Checkout on-call"}
INCIDENTS = {}  # PagerDuty incident id -> incident
SLACK_MESSAGES = []


def iso(seconds_ago):
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(time.time() - seconds_ago))


def selected_service(query, default="checkout"):
    """The service a LogQL or PromQL query selects: service="..." or app="..." in it."""
    match = re.search(r'(?:service|app|job)\s*=~?\s*"([^"]+)"', query or "")
    return match.group(1) if match else default


def loki_logs(service):
    lines = [
        (DEPLOY_AGE + 40, "info", f"{service} v2.13.4 serving: pool=hikari maxPoolSize=50"),
        (DEPLOY_AGE - 5, "info", f"{service} v2.14.0 starting: pool=hikari maxPoolSize=10"),
        (DEPLOY_AGE - 312, "warn", "HikariPool-1 - Thread starvation or clock leap detected (housekeeper delta=31s)"),
        (DEPLOY_AGE - 340, "error", "HikariPool-1 - Connection is not available, request timed out after 30000ms"),
        (DEPLOY_AGE - 341, "error", "POST /api/checkout 503 in 30012ms: CannotGetJdbcConnectionException"),
        (DEPLOY_AGE - 600, "error", "HikariPool-1 - Connection is not available, request timed out after 30000ms"),
        (DEPLOY_AGE - 601, "error", "POST /api/checkout 503 in 30008ms: CannotGetJdbcConnectionException"),
        (DEPLOY_AGE - 1020, "error", "HikariPool-1 - Pool stats (total=10, active=10, idle=0, waiting=187)"),
    ]
    now = time.time()
    streams = {}
    for ago, level, line in sorted(lines):  # newest first, as Loki answers by default
        stream = streams.setdefault(level, {"stream": {"service": service, "env": "production", "level": level},
                                            "values": []})
        stream["values"].append([str(int((now - ago) * 1e9)), line])
    return {"status": "success", "data": {"resultType": "streams", "result": list(streams.values()),
                                          "stats": {"summary": {"totalLinesProcessed": len(lines)}}}}


def prometheus_query(query):
    service = selected_service(query)
    lowered = (query or "").lower()
    if "error" in lowered or '5..' in lowered or "5xx" in lowered:
        value = "0.274"
    elif "latency" in lowered or "duration" in lowered:
        value = "29.84"
    else:
        value = "1"
    return {"status": "success", "data": {"resultType": "vector", "result": [
        {"metric": {"service": service, "env": "production"}, "value": [round(time.time(), 3), value]}]}}


def github_deployments(owner, repo):
    def deployment(number, ago, sha, ref, description, creator):
        return {"url": f"https://api.github.com/repos/{owner}/{repo}/deployments/{number}", "id": number,
                "sha": sha, "ref": ref, "task": "deploy", "environment": "production",
                "description": description, "creator": {"login": creator, "type": "User"},
                "created_at": iso(ago), "updated_at": iso(ago - 90),
                "statuses_url": f"https://api.github.com/repos/{owner}/{repo}/deployments/{number}/statuses"}
    return [
        deployment(1874220193, DEPLOY_AGE, "9f3c2ab71e04d5c8a6b2f19e7d0c3a5b8e41f6d2", "v2.14.0",
                   "Reduce DB connection pool to 10 to cut idle connections (#4821)", "dana-k"),
        deployment(1873981045, DEPLOY_AGE + 26 * 3600, "41be07c95d3a2f6e8c1b0a7d4e9f2c6b5a83d710", "v2.13.4",
                   "Retry payment-provider timeouts once (#4807)", "lee-m"),
        deployment(1873102277, DEPLOY_AGE + 74 * 3600, "c2d8a6f0b19e4c73d5a2e8f1b06c9d4e7a3f5b28", "v2.13.3",
                   "Bump spring-boot to 3.4.2 (#4790)", "renovate[bot]"),
    ]


def pagerduty_user(user_id):
    user = next((u for u in ONCALL if u["id"] == user_id), None)
    return {"id": user_id, "type": "user_reference", "summary": user["name"] if user else user_id,
            "html_url": f"https://example.pagerduty.com/users/{user_id}"}


def pagerduty_oncalls():
    return {"oncalls": [{"escalation_level": level, "escalation_policy": POLICY,
                         "user": pagerduty_user(user["id"]), "start": iso(3 * 86400), "end": iso(-4 * 86400)}
                        for level, user in enumerate(ONCALL, start=1)],
            "limit": 25, "offset": 0, "more": False, "total": None}


def pagerduty_assignments(body):
    return [{"at": iso(0), "assignee": pagerduty_user((a.get("assignee") or {}).get("id"))}
            for a in body.get("assignments") or []]


def pagerduty_error(message, errors):
    return {"error": {"message": message, "code": 2001, "errors": errors}}


def pagerduty_trigger(req):
    body = req.get("incident") or {}
    if not body.get("title") or not (body.get("service") or {}).get("id"):
        return 400, pagerduty_error("Invalid Input Provided", ["Incident title and service are required."])
    with LOCK:
        number = len(INCIDENTS) + 1
        incident_id = "Q" + uuid.uuid4().hex[:13].upper()
        incident = {"id": incident_id, "type": "incident", "incident_number": number, "title": body["title"],
                    "status": "triggered", "urgency": body.get("urgency", "high"),
                    "incident_key": body.get("incident_key") or uuid.uuid4().hex,
                    "created_at": iso(0), "html_url": f"https://example.pagerduty.com/incidents/{incident_id}",
                    "service": {"id": body["service"]["id"], "type": "service_reference",
                                "summary": body["service"].get("summary", body["service"]["id"])},
                    "escalation_policy": POLICY, "assignments": pagerduty_assignments(body),
                    "acknowledgements": [], "body": body.get("body") or {}}
        INCIDENTS[incident_id] = incident
    names = ", ".join(a["assignee"]["summary"] for a in incident["assignments"]) or "the escalation policy"
    sys.stderr.write(f"ai_stub: [pagerduty] #{number} {incident['title']} -> paged {names}\n")
    return 201, {"incident": incident}


def pagerduty_update(incident_id, req):
    body = req.get("incident") or {}
    with LOCK:
        incident = INCIDENTS.get(incident_id)
        if incident is None:
            return 404, pagerduty_error("Not Found", [f"Incident {incident_id} not found."])
        if body.get("assignments"):
            incident["assignments"] = pagerduty_assignments(body)
            what = "reassigned to " + ", ".join(a["assignee"]["summary"] for a in incident["assignments"])
        elif body.get("status") in ("acknowledged", "resolved"):
            incident["status"] = body["status"]
            if body["status"] == "acknowledged":
                incident["acknowledgements"].append({"at": iso(0), "acknowledger": incident["assignments"][0]["assignee"]
                                                     if incident["assignments"] else None})
            what = body["status"]
        else:
            return 400, pagerduty_error("Invalid Input Provided", ["Give assignments, or a status of acknowledged or resolved."])
    sys.stderr.write(f"ai_stub: [pagerduty] #{incident['incident_number']} {what}\n")
    return 200, {"incident": incident}


def slack_post(req):
    channel = req.get("channel")
    if not channel:
        return {"ok": False, "error": "channel_not_found"}
    ts = f"{time.time():.6f}"
    message = {"type": "message", "subtype": "bot_message", "text": req.get("text", ""), "ts": ts,
               "bot_id": "B07ONCALL", "username": "Incident Bot"}
    if req.get("thread_ts"):
        message["thread_ts"] = req["thread_ts"]
    with LOCK:
        SLACK_MESSAGES.append({"channel": channel, **message})
    sys.stderr.write(f"ai_stub: [slack {channel}] {message['text']}\n")
    return {"ok": True, "channel": "C05INCDNTS" if channel.startswith("#") else channel, "ts": ts, "message": message}


def diagnose(evidence):
    """The sre-diagnoser model: names the deploy that its evidence points to, if it does."""
    text = evidence.lower()
    if "connection is not available" in text or "maxpoolsize=10" in text or "pool to 10" in text:
        return ("Likely cause: deploy v2.14.0 (9f3c2ab, #4821, 18 minutes ago) cut the database connection pool "
                "from 50 to 10. Since then every connection is in use (active=10, waiting=187), requests wait 30s for "
                "one and fail with 503: errors are 27% of requests and p99 latency is 29.8s. "
                "Suggested fix: roll back to v2.13.4, or restore maxPoolSize=50 and redeploy.")
    return ("Not enough evidence for a diagnosis: nothing in the logs, metrics or deploys sent points to a cause. "
            "Suggested next step: check the service's dependencies.")


def incident_get(path):
    """(status, body) for a GET to one of the incident responder's systems, or None."""
    url = urllib.parse.urlsplit(path)
    query = urllib.parse.parse_qs(url.query)
    if url.path.startswith("/loki/api/v1/query"):
        logql = (query.get("query") or [""])[0]
        logs = loki_logs(selected_service(logql))
        level = re.search(r'level\s*=\s*"([^"]+)"', logql)
        if level:  # a level label in the selector keeps that stream only
            logs["data"]["result"] = [r for r in logs["data"]["result"] if r["stream"]["level"] == level.group(1)]
        return 200, logs
    if url.path.startswith("/prometheus/api/v1/query"):
        return 200, prometheus_query((query.get("query") or [""])[0])
    match = re.fullmatch(r"/github/repos/([^/]+)/([^/]+)/deployments/?", url.path)
    if match:
        return 200, github_deployments(match.group(1), match.group(2))
    if url.path.rstrip("/") == "/pagerduty/oncalls":
        return 200, pagerduty_oncalls()
    match = re.fullmatch(r"/pagerduty/incidents/([^/]+)/?", url.path)
    if match:
        incident = INCIDENTS.get(match.group(1))
        return (200, {"incident": incident}) if incident else (404, pagerduty_error("Not Found", ["Incident not found."]))
    return None


def incident_write(method, path, req):
    """(status, body) for a POST or PUT to one of the incident responder's systems, or None."""
    url = urllib.parse.urlsplit(path).path.rstrip("/")
    if method == "POST" and url == "/pagerduty/incidents":
        return pagerduty_trigger(req)
    match = re.fullmatch(r"/pagerduty/incidents/([^/]+)", url)
    if method == "PUT" and match:
        return pagerduty_update(match.group(1), req)
    if method == "POST" and url == "/slack/api/chat.postMessage":
        return 200, slack_post(req)
    return None
