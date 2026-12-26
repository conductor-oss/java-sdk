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
package examples.incident;

import java.text.MessageFormat;
import java.util.Locale;
import java.util.ResourceBundle;

final class IncidentMessages {

    private static final Locale LOCALE = Locale.ENGLISH;
    private static final ResourceBundle BUNDLE =
            ResourceBundle.getBundle("examples.incident.IncidentMessages", LOCALE);

    private IncidentMessages() {}

    static String get(String key, Object... args) {
        return new MessageFormat(BUNDLE.getString(key), LOCALE).format(args);
    }
}
