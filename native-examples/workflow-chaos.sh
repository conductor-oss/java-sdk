#!/bin/bash
# Every branches and conformance case (270 native workflow executions) on several worker processes
# under random, seeded faults: workers killed, paused and cut off from the server. Each execution
# must end as it does without faults: same result, same drawing, a replay that matches the code.
# See src/main/java/durability/WorkflowChaos.java for the settings (CHAOS_SUITES, CHAOS_ONLY,
# CHAOS_FAULTS, CHAOS_FAULT_INTERVAL, CHAOS_WORKERS, CHAOS_PARALLEL, CHAOS_SEED, ...).
# Needs a server built from the conductor branch on CHAOS_SERVER_PORT (default 8099; never 8080).
# Exit status: 0 when every case passed.
set -u
case ",${CHAOS_SERVER_PORT:-8099},${CHAOS_PROXY_PORT:-18198}," in *,8080,*) echo "refusing to touch port 8080"; exit 2;; esac
HERE="$(cd "$(dirname "$0")" && pwd)"
LIB="$HERE/build/install/native-examples/lib"
TESTS="$HERE/build/classes/java/test" # the branches and conformance suites are test sources
[ -d "$LIB" ] && [ -d "$TESTS" ] || { echo "run ./gradlew :native-examples:installDist :native-examples:testClasses first"; exit 2; }
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
cd "$HERE"
exec "$JAVA" -cp "$LIB/*:$TESTS" durability.WorkflowChaos
