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
package examples.incident.infrastructure;

import com.fasterxml.jackson.annotation.JsonProperty;

public class Slack {

    public record PostMessageRequest(String channel, String text, @JsonProperty("thread_ts") String threadTs) {
    }

    public record PostMessageResponse(boolean ok, String error, String channel, String ts, Message message) {
    }

    public record Message(String type, String text, String ts, @JsonProperty("thread_ts") String threadTs,
                          @JsonProperty("bot_id") String botId, String username) {
    }
}
