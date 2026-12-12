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

import java.util.Optional;

/**
 * How a {@link HumanCall#awaitUnless} wait ended: answered, ended by its condition, or timed out.
 * Only an answered wait has an {@link #answer()}.
 */
public final class HumanOutcome<T> {

    public enum Ended {
        /** Someone completed the human task; {@link #answer()} holds what they sent. */
        ANSWERED,
        /** The condition held first; the human task was closed unanswered. */
        CONDITION,
        /** Nobody answered within the timeout. */
        TIMEOUT
    }

    private final Ended ended;
    private final T answer;

    private HumanOutcome(Ended ended, T answer) {
        this.ended = ended;
        this.answer = answer;
    }

    public static <T> HumanOutcome<T> answered(T answer) {
        return new HumanOutcome<>(Ended.ANSWERED, answer);
    }

    public static <T> HumanOutcome<T> condition() {
        return new HumanOutcome<>(Ended.CONDITION, null);
    }

    public static <T> HumanOutcome<T> timeout() {
        return new HumanOutcome<>(Ended.TIMEOUT, null);
    }

    public Ended ended() {
        return ended;
    }

    /** What the person sent; empty unless the wait ended {@link Ended#ANSWERED}. */
    public Optional<T> answer() {
        return Optional.ofNullable(answer);
    }

    @Override
    public String toString() {
        return ended == Ended.ANSWERED ? "ANSWERED(" + answer + ")" : ended.name();
    }
}
