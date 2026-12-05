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
package org.conductoross.conductor.sdk.testing;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.conductoross.conductor.sdk.internal.Json;

/** What the two test engines read alike from what the SDK sends the server. */
final class Waits {

    private static final Pattern DURATION_PART = Pattern.compile("(\\d+)\\s*([dhms])");
    private static final DateTimeFormatter UNTIL =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z").withZone(ZoneOffset.UTC);

    private Waits() {}

    /** A WAIT's {@code duration}, in the server's form ({@code "1d 2h 3m 4s"}); null when it has none. */
    static Duration duration(Map<String, Object> input) {
        if (!(input.get("duration") instanceof String d)) {
            return null;
        }
        Duration total = Duration.ZERO;
        Matcher m = DURATION_PART.matcher(d);
        while (m.find()) {
            long n = Long.parseLong(m.group(1));
            total = total.plus(switch (m.group(2)) {
                case "d" -> Duration.ofDays(n);
                case "h" -> Duration.ofHours(n);
                case "m" -> Duration.ofMinutes(n);
                default -> Duration.ofSeconds(n);
            });
        }
        return total;
    }

    /** A WAIT's {@code until} ({@code "yyyy-MM-dd HH:mm UTC"}); null when it has none. */
    static Instant until(Map<String, Object> input) {
        return input.get("until") instanceof String until ? ZonedDateTime.parse(until, UNTIL).toInstant() : null;
    }

    /** JSON text as the server reads a response body: the parsed value, else the text itself. */
    static Object parse(String json) {
        try {
            return Json.MAPPER.readValue(json, Object.class);
        } catch (Exception e) {
            return json;
        }
    }
}
