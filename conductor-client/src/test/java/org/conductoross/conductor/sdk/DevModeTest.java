/*
 * Copyright 2026 Conductor Authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * <p>
 * http://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package org.conductoross.conductor.sdk;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Dev mode turns on by itself in a JVM started for a debugger. */
class DevModeTest {

    @Test
    void aJvmStartedForADebuggerIsFound() {
        // as IntelliJ's Debug starts it
        assertTrue(Workers.debuggerAttached(List.of("-Xmx512m",
                "-agentlib:jdwp=transport=dt_socket,address=127.0.0.1:52345,suspend=y,server=n", "-Dfile.encoding=UTF-8")));
        // as Gradle's --debug-jvm starts it
        assertTrue(Workers.debuggerAttached(List.of("-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=*:5005")));
        // the older forms
        assertTrue(Workers.debuggerAttached(List.of("-Xdebug", "-Xrunjdwp:transport=dt_socket,server=y,address=5005")));
    }

    @Test
    void aJvmWithoutTheDebugAgentIsNot() {
        assertFalse(Workers.debuggerAttached(List.of()));
        assertFalse(Workers.debuggerAttached(List.of("-Xmx512m", "-javaagent:/opt/otel.jar", "-Dname=jdwp")));
    }
}
