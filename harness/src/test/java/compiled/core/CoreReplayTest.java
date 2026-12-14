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
package compiled.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The runs a server records are what the core language says they are. Each workflow's Java is
 * read from source into the core language and checked against its rules; each recorded run is
 * then replayed through the reference interpreter ({@link Replay}): given the run's input and the
 * answers its steps got, the interpreter asks the steps the record has and ends as the record
 * ended. The runs are those of {@link CoreRows}, made here; on a server that is given
 * ({@code -PconductorServerUrl}), also those the compiled-workflow suites left there.
 *
 * <pre>
 *   ./gradlew :harness:serverTest --tests 'compiled.core.*'
 * </pre>
 */
@Tag("server")
class CoreReplayTest {

    @Test
    void recordedRunsAreWhatTheCoreLanguageSays() throws IOException {
        Evidence evidence = Evidence.get();
        Map<String, Integer> verdicts = new TreeMap<>();
        List<String> different = new ArrayList<>(evidence.wrong);
        List<String> notes = new ArrayList<>();
        Map<String, Integer> departs = new TreeMap<>();
        List<String> departures = new ArrayList<>();
        for (Evidence.Recording r : evidence.recordings) {
            Replay.Result result;
            try {
                result = Replay.check(r.program(), r.record(), !r.compiled());
            } catch (RuntimeException e) {
                result = new Replay.Result(Replay.Verdict.DIFFERENT, "the interpreter failed: " + e);
            }
            verdicts.merge((r.compiled() ? "compiled " : "native   ") + result.verdict(), 1, Integer::sum);
            if (result.verdict() == Replay.Verdict.DIFFERENT) {
                different.add(r.workflow() + " " + r.record().id() + " input " + r.record().input() + ": " + result.detail());
            } else if (result.detail() != null) {
                notes.add("  " + result.verdict() + " " + r.workflow() + " " + r.record().id() + ": " + result.detail());
            }
            if (result.verdict() != Replay.Verdict.DIFFERENT && result.verdict() != Replay.Verdict.NOT_COMPARED) {
                // where the host departs from the language's rules, as the Conductor binding says it does
                Replay.Result byRules;
                try {
                    byRules = Replay.check(r.program(), r.record(), !r.compiled(), Run.Variant.RULES, Run.Host.LANGUAGE);
                } catch (RuntimeException e) {
                    byRules = new Replay.Result(Replay.Verdict.DIFFERENT, "the interpreter failed: " + e);
                }
                if (byRules.verdict() == Replay.Verdict.DIFFERENT) {
                    departs.merge(r.compiled() ? "the server" : "Java", 1, Integer::sum);
                    departures.add("  " + (r.compiled() ? "the server" : "Java") + " departs: " + r.workflow() + " " + r.record().id() + " input "
                            + r.record().input() + ": by the rules, " + byRules.detail());
                }
            }
        }
        List<String> summary = new ArrayList<>();
        summary.add("workflows " + evidence.workflows.size() + ", read into the core language and valid " + evidence.programs + ", runs replayed "
                + evidence.recordings.size());
        evidence.notRead.forEach((why, n) -> summary.add("  not read: " + why + " " + n));
        summary.add("  compiled workflows whose definition on the server is not today's (not replayed): " + evidence.stale);
        verdicts.forEach((v, n) -> summary.add("  " + v + " " + n));
        departs.forEach((host, n) -> summary.add("  runs in which " + host + " departs from the rules, as the bindings say: " + n));
        evidence.limited.forEach((w, l) -> summary.add("  valid, with what the translation does not do: " + w + ": " + l));
        different.forEach(d -> summary.add("  DIFFERENT " + d));
        Path out = Path.of("build/core-replay");
        Files.createDirectories(out);
        List<String> all = new ArrayList<>(summary);
        all.addAll(notes);
        all.addAll(departures);
        all.addAll(evidence.report);
        Files.write(out.resolve("report.txt"), all);
        summary.forEach(System.out::println);
        assertTrue(different.isEmpty(), String.join("\n", summary));
        assertTrue(!evidence.recordings.isEmpty(), "no recorded runs");
    }
}
