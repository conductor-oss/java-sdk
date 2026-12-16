/*
 * Copyright 2024 Conductor Authors.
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
package io.orkes.conductor.client;

import java.io.IOException;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;

import com.netflix.conductor.client.exception.ConductorClientException;
import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.client.http.Param;
import com.netflix.conductor.client.metrics.PayloadKind;

import io.orkes.conductor.client.http.ApiCallback;
import io.orkes.conductor.client.http.ApiResponse;
import io.orkes.conductor.client.http.OrkesAuthentication;
import io.orkes.conductor.client.http.Pair;
import io.orkes.conductor.client.http.TokenRefreshInterceptor;

import lombok.extern.slf4j.Slf4j;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Request;
import okhttp3.Response;

/**
 * This class exists to maintain backward compatibility and facilitate the
 * migration for
 * users of orkes-conductor-client v2.
 */
@Slf4j
public class ApiClient extends ConductorClient {

    private final OrkesAuthentication authentication;

    public ApiClient(String rootUri, String keyId, String secret) {
        this(ApiClient.builder()
                .basePath(rootUri)
                .credentials(keyId, secret));
    }

    public ApiClient(String rootUri) {
        super(rootUri);
        this.authentication = null;
    }

    public ApiClient() {
        this(createBuilderWithEnvVars());
    }

    private static ApiClientBuilder createBuilderWithEnvVars() {
        ApiClientBuilder builder = builder().useEnvVariables(true);
        builder.applyEnvVariables();
        return builder;
    }

    private ApiClient(ApiClientBuilder builder) {
        super(builder);
        this.authentication = builder.authentication;
        if (authentication != null && authentication.isPlgMode()) {
            setBasePath(authentication.getEndpoint());
        }
    }

    /**
     * Returns the current authentication token if key/secret credentials are
     * configured.
     * 
     * @return the authentication token, or null if no credentials are configured
     */
    public String getToken() {
        if (authentication == null) {
            return null;
        }
        return authentication.getToken();
    }

    public Call buildCall(
            String path,
            String method,
            List<Pair> pathParams,
            List<Pair> queryParams,
            Object body,
            Map<String, String> headers) {
        Request request = buildRequest(method, path, toParamList(pathParams), toParamList(queryParams), headers, body);
        return okHttpClient.newCall(request);
    }

    /**
     * Regional routing can be detected after construction: the first PLG exchange may
     * fail transiently (e.g. a 503) and leave the constructor in LEGACY, with PLG mode
     * resolving only on a later lazy token mint. The mint is driven by the header
     * supplier, which runs <em>after</em> the URL is built in the superclass, so simply
     * re-reading {@code isPlgMode()} here would still see LEGACY on the first
     * post-detection request. We therefore force the mint up front (for non-mint paths
     * only — the token endpoints carry no auth and must not recurse into minting), so
     * the mode is resolved and the base URL is re-pointed at the regional endpoint
     * BEFORE {@code buildUrl} reads it. The first post-detection request and every later
     * one then reach the regional host. No-op for non-PLG clients.
     */
    @Override
    protected Request buildRequest(
            String method,
            String path,
            List<Param> pathParams,
            List<Param> queryParams,
            Map<String, String> headers,
            Object body,
            PayloadKind payloadKind) {
        if (authentication != null && !isMintPath(path)) {
            // Resolve PLG/legacy mode (cached after the first successful mint) before the
            // URL is built. Any failure surfaces identically to the header supplier's own
            // getToken() call inside super.buildRequest, so this adds no new failure mode.
            authentication.getToken();
            if (authentication.isPlgMode()) {
                String regionalEndpoint = authentication.getEndpoint();
                if (regionalEndpoint != null && !regionalEndpoint.equals(getBasePath())) {
                    setBasePath(regionalEndpoint);
                }
            }
        }
        return super.buildRequest(method, path, pathParams, queryParams, headers, body, payloadKind);
    }

    /** The token mint endpoints carry no auth and must never trigger a (recursive) mint. */
    private static boolean isMintPath(String path) {
        return path != null && (path.endsWith("/oauth2/token") || path.endsWith("/token"));
    }

    private List<Param> toParamList(List<Pair> pairList) {
        List<Param> params = new ArrayList<>();
        if (pairList != null) {
            params.addAll(pairList.stream()
                    .map(it -> new Param(it.getName(), it.getValue()))
                    .collect(Collectors.toList()));
        }

        return params;
    }

    /**
     * {@link #executeAsync(Call, Type, ApiCallback)}
     *
     * @param <T>      Type
     * @param call     An instance of the Call object
     * @param callback ApiCallback&lt;T&gt;
     */
    public <T> void executeAsync(Call call, ApiCallback<T> callback) {
        executeAsync(call, null, callback);
    }

    /**
     * Execute HTTP call asynchronously.
     *
     * @param <T>        Type
     * @param call       The callback to be executed when the API call finishes
     * @param returnType Return type
     * @param callback   ApiCallback
     */
    @SuppressWarnings("unchecked")
    public <T> void executeAsync(Call call, final Type returnType, final ApiCallback<T> callback) {
        call.enqueue(new Callback() {
            @Override
            public void onResponse(@NotNull Call call, @NotNull Response response) {
                T result;
                try {
                    result = (T) handleResponse(response, returnType);
                } catch (ConductorClientException e) {
                    callback.onFailure(e, response.code(), response.headers().toMultimap());
                    return;
                }
                callback.onSuccess(
                        result, response.code(), response.headers().toMultimap());
            }

            @Override
            public void onFailure(@NotNull Call call, @NotNull IOException e) {
                callback.onFailure(new ConductorClientException(e), 0, null);
            }
        });
    }

    public <T> ApiResponse<T> execute(Call call) throws ConductorClientException {
        return execute(call, null);
    }

    /**
     * Execute HTTP call and deserialize the HTTP response body into the given
     * return type.
     *
     * @param returnType The return type used to deserialize HTTP response body
     * @param <T>        The return type corresponding to (same with) returnType
     * @param call       Call
     * @return ApiResponse object containing response status, headers and data,
     *         which is a Java
     *         object deserialized from response body and would be null when
     *         returnType is null.
     * @throws ConductorClientException If fail to execute the call
     */
    public <T> ApiResponse<T> execute(Call call, Type returnType) {
        try {
            Response response = call.execute();
            T data = handleResponse(response, returnType);
            return new ApiResponse<T>(response.code(), response.headers().toMultimap(), data);
        } catch (IOException e) {
            throw new ConductorClientException(e);
        }
    }

    public static ApiClientBuilder builder() {
        return new ApiClientBuilder();
    }

    public static class ApiClientBuilder extends Builder<ApiClientBuilder> {

        OrkesAuthentication authentication;

        public ApiClientBuilder credentials(String key, String secret) {
            if (StringUtils.isBlank(key) || StringUtils.isBlank(secret)) {
                log.warn("key or secret supplied is blank - ignoring.  Client will not use authentication");
                return this;
            }

            this.authentication = new OrkesAuthentication(key, secret);
            this.addHeaderSupplier(this.authentication);
            this.configureOkHttp(b -> b.addInterceptor(new TokenRefreshInterceptor(this.authentication)));
            return this;
        }

        @Override
        public ApiClient build() {
            if (isUseEnvVariables()) {
                applyEnvVariables();
            }

            return new ApiClient(this);
        }

        /**
         * Resolves credentials from environment on top of the base-path chain:
         * {@code CONDUCTOR_AUTH_KEY} → {@code CONDUCTOR_SERVER_AUTH_KEY}, same order for the secret.
         */
        @Override
        protected void applyEnvVariables() {
            super.applyEnvVariables();

            String authKey = envOrDefault("CONDUCTOR_AUTH_KEY", envOrDefault("CONDUCTOR_SERVER_AUTH_KEY", null));
            String authSecret = envOrDefault(
                    "CONDUCTOR_AUTH_SECRET", envOrDefault("CONDUCTOR_SERVER_AUTH_SECRET", null));

            if (authKey != null && authSecret != null) {
                this.credentials(authKey, authSecret);
            }
        }
    }

}
