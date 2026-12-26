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

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

public interface ConductorUtils {

    String DEFAULT_HOST = "http://localhost:8765";
    HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    JsonMapper JSON = JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    static <T> T getResponseWithEncodedQuery(String serviceName, String queryTemplate, String pathTemplate, Class<T> responseType) {
        final var query = URLEncoder.encode(String.format(queryTemplate, serviceName), StandardCharsets.UTF_8);
        final var path = String.format(pathTemplate, query);
        final var url = DEFAULT_HOST.concat(path);
        final var request = HttpRequest.newBuilder(URI.create(url)).GET().build();

        try {
            final var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IOException(String.format("GET %s answered %s: %s", url, response.statusCode(), response.body()));
            }
            String body = response.body();
            return JSON.readValue(body, responseType);
        } catch (IOException | InterruptedException e) {
            throw new RuntimeException(e);
        }
    }
}
