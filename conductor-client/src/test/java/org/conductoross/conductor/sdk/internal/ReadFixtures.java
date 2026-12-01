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
package org.conductoross.conductor.sdk.internal;

/**
 * Values declared in a compilation unit of their own, as application code declares them: javac
 * switches on these enums through a {@code $SwitchMap$} table, and reads these fields with
 * {@code GETSTATIC}, since they are not compile-time constants.
 */
public final class ReadFixtures {

    private ReadFixtures() {}

    public enum Tier {
        GOLD,
        SILVER
    }

    public enum Region {
        EU,
        US,
        ASIA
    }

    public static final Integer LIMIT = 100;

    public static final Tier DEFAULT_TIER = Tier.SILVER;
}
