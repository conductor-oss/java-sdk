/*
 * Copyright 2022 Conductor Authors.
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
package com.netflix.conductor.client.http;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.net.Proxy;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.client.exception.ConductorClientException;
import com.netflix.conductor.client.metrics.ApiClientMetrics;
import com.netflix.conductor.client.metrics.MetricsCollector;
import com.netflix.conductor.client.metrics.PayloadKind;
import com.netflix.conductor.common.config.ObjectMapperProvider;

import io.orkes.conductor.client.ApiClient;

import lombok.SneakyThrows;
import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.internal.http.HttpMethod;
import okio.BufferedSink;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;

public class ConductorClient {
    private static final Logger LOGGER = LoggerFactory.getLogger(ConductorClient.class);
    /** Idle connections kept for reuse unless {@link Builder#connectionPoolConfig} says otherwise. */
    static final int DEFAULT_MAX_IDLE_CONNECTIONS = 256;

    protected OkHttpClient okHttpClient;
    protected final String basePath;
    protected final ObjectMapper objectMapper;
    private final boolean verifyingSsl;
    private final InputStream sslCaCert;
    private final KeyManager[] keyManagers;
    private final List<HeaderSupplier> headerSuppliers;
    private final MetricsCollector metricsCollector;
    private final boolean retransmitRequestBodies;
    private final long[] retryWaitsMillis;

    public static Builder<?> builder() {
        return new Builder<>();
    }

    @SneakyThrows
    protected ConductorClient(Builder<?> builder) {
        builder.validateAndAssignDefaults();
        final OkHttpClient.Builder okHttpBuilder = builder.okHttpClientBuilder;
        this.objectMapper = builder.objectMapperSupplier.get();
        this.basePath = builder.basePath;
        this.verifyingSsl = builder.verifyingSsl;
        this.sslCaCert = builder.sslCaCert;
        this.keyManagers = builder.keyManagers;
        this.headerSuppliers = builder.headerSupplier();
        this.metricsCollector = builder.metricsCollector;
        this.retransmitRequestBodies = builder.retransmitRequestBodies;
        this.retryWaitsMillis = builder.retryWaitsMillis.clone();

        if (this.metricsCollector != null) {
            ApiClientMetrics apiClientMetrics = this.metricsCollector.getApiClientMetrics();
            if (apiClientMetrics != null && apiClientMetrics != ApiClientMetrics.NOOP) {
                okHttpBuilder.addInterceptor(new ApiClientMetricsOkHttpInterceptor(apiClientMetrics));
            }
        }

        if (builder.connectTimeout > -1) {
            okHttpBuilder.connectTimeout(builder.connectTimeout, TimeUnit.MILLISECONDS);
        }

        if (builder.readTimeout > -1) {
            okHttpBuilder.readTimeout(builder.readTimeout, TimeUnit.MILLISECONDS);
        }

        if (builder.writeTimeout > -1) {
            okHttpBuilder.writeTimeout(builder.writeTimeout, TimeUnit.MILLISECONDS);
        }

        if (builder.callTimeout > -1) {
            okHttpBuilder.callTimeout(builder.callTimeout, TimeUnit.MILLISECONDS);
        }

        if (builder.proxy != null) {
            okHttpBuilder.proxy(builder.proxy);
        }

        okHttpBuilder.protocols(List.of(Protocol.HTTP_1_1, Protocol.HTTP_2));
        okHttpBuilder.addNetworkInterceptor(this::markConnected);

        ConnectionPoolConfig connectionPoolConfig = builder.connectionPoolConfig;
        if (connectionPoolConfig != null) {
            okHttpBuilder.connectionPool(new ConnectionPool(
                    connectionPoolConfig.getMaxIdleConnections(),
                    connectionPoolConfig.getKeepAliveDuration(),
                    connectionPoolConfig.getTimeUnit()));
        } else {
            // OkHttp keeps 5 idle connections by default. A worker host polls with one thread per
            // task type and per hosted workflow, so it holds far more than 5 connections; each one
            // over 5 was closed whenever it went idle between polls and opened again on the next,
            // tens of new connections a second that filled the host with TIME_WAIT sockets until
            // it ran out of local ports.
            okHttpBuilder.connectionPool(new ConnectionPool(DEFAULT_MAX_IDLE_CONNECTIONS, 5, TimeUnit.MINUTES));
        }

        if (!verifyingSsl) {
            unsafeClient(okHttpBuilder);
        } else if (sslCaCert != null) {
            trustCertificates(okHttpBuilder);
        }

        this.okHttpClient = okHttpBuilder.build();
        this.headerSuppliers.forEach(it -> it.init(this));
    }

    public ConductorClient() {
        this(new Builder<>());
    }

    public ConductorClient(String basePath) {
        this(new Builder<>().basePath(basePath));
    }

    /**
     * A client configured from the environment: the server from {@code CONDUCTOR_SERVER_URL}
     * (default {@code http://localhost:8080/api}), and key credentials from {@code
     * CONDUCTOR_AUTH_KEY} and {@code CONDUCTOR_AUTH_SECRET} when both are set.
     */
    public static ConductorClient fromEnvironment() {
        return new ApiClient();
    }

    public String getBasePath() {
        return basePath;
    }

    /**
     * Returns the {@link MetricsCollector} associated with this client, or
     * {@code null} if none was set at build time. Downstream clients
     * ({@code TaskClient}, {@code WorkflowClient}) use this to auto-register
     * themselves as listeners when metrics are wired through the builder.
     */
    public MetricsCollector getMetricsCollector() {
        return metricsCollector;
    }

    public void shutdown() {
        okHttpClient.dispatcher().executorService().shutdown();
        okHttpClient.connectionPool().evictAll();
        if (okHttpClient.cache() != null) {
            try {
                okHttpClient.cache().close();
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
    }

    /**
     * Sets the read timeout for HTTP connections.
     *
     * @param timeout the timeout value
     * @param unit    the time unit of the timeout
     */
    public void setReadTimeout(long timeout, TimeUnit unit) {
        this.okHttpClient = okHttpClient.newBuilder()
                .readTimeout(timeout, unit)
                .build();
    }

    /**
     * Sets the read timeout for HTTP connections in milliseconds.
     *
     * @param timeoutMillis the timeout value in milliseconds
     */
    public void setReadTimeout(long timeoutMillis) {
        setReadTimeout(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    /**
     * Sets the write timeout for HTTP connections.
     *
     * @param timeout the timeout value
     * @param unit    the time unit of the timeout
     */
    public void setWriteTimeout(long timeout, TimeUnit unit) {
        this.okHttpClient = okHttpClient.newBuilder()
                .writeTimeout(timeout, unit)
                .build();
    }

    /**
     * Sets the write timeout for HTTP connections in milliseconds.
     *
     * @param timeoutMillis the timeout value in milliseconds
     */
    public void setWriteTimeout(long timeoutMillis) {
        setWriteTimeout(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    /**
     * Sets the connect timeout for HTTP connections.
     *
     * @param timeout the timeout value
     * @param unit    the time unit of the timeout
     */
    public void setConnectTimeout(long timeout, TimeUnit unit) {
        this.okHttpClient = okHttpClient.newBuilder()
                .connectTimeout(timeout, unit)
                .build();
    }

    /**
     * Sets the connect timeout for HTTP connections in milliseconds.
     *
     * @param timeoutMillis the timeout value in milliseconds
     */
    public void setConnectTimeout(long timeoutMillis) {
        setConnectTimeout(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    public ConductorClientResponse<Void> execute(ConductorClientRequest req) {
        return execute(req, null);
    }

    public <T> ConductorClientResponse<T> execute(ConductorClientRequest req, TypeReference<T> typeReference) {
        Map<String, String> headerParams = req.getHeaderParams() == null ? new HashMap<>()
                : new HashMap<>(req.getHeaderParams());
        List<Param> pathParams = req.getPathParams() == null ? new ArrayList<>() : new ArrayList<>(req.getPathParams());
        List<Param> queryParams = req.getQueryParams() == null ? new ArrayList<>()
                : new ArrayList<>(req.getQueryParams());

        Request request = buildRequest(req.getMethod().toString(),
                req.getPath(),
                pathParams,
                queryParams,
                headerParams,
                req.getBody(),
                req.getPayloadKind());

        long[] waits = isRetried(req) ? retryWaitsMillis : NO_RETRIES;
        for (int attempt = 0; ; attempt++) {
            Call call = okHttpClient.newCall(request);
            AtomicBoolean connected = new AtomicBoolean();
            attempts.put(call, connected);
            try {
                try {
                    if (typeReference == null) {
                        execute(call, null);
                        return null;
                    }
                    return execute(call, typeReference.getType());
                } finally {
                    attempts.remove(call);
                }
            } catch (ConductorClientException e) {
                if (attempt >= waits.length || !isWorthAnotherTry(e, connected.get(), req.getRetry() == ConductorClientRequest.Retry.ALSO_IF_UNKNOWN)) {
                    throw e;
                }
                LOGGER.debug("{} {} got no answer ({}), attempt {} of {}", req.getMethod(), req.getPath(),
                        e.getMessage(), attempt + 1, waits.length + 1);
                try {
                    Thread.sleep(waits[attempt]);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private static final long[] NO_RETRIES = {};

    /**
     * The attempts in flight, each with a mark that is set when the connection is made. Not set,
     * the server did not get the request. Set, the server might have got it: the mark is set before
     * the request is written, because a write that fails can still reach the server. The mark
     * is kept by call and not in the request, because an interceptor can replace the request.
     */
    private final Map<Call, AtomicBoolean> attempts = new ConcurrentHashMap<>();

    /** Runs when the connection is made, before the request is written to it. */
    private Response markConnected(Interceptor.Chain chain) throws IOException {
        AtomicBoolean connected = attempts.get(chain.call());
        if (connected != null) {
            connected.set(true);
        }
        return chain.proceed(chain.request());
    }

    /**
     * Whether a request is sent again at all: only one that says so ({@link
     * ConductorClientRequest.Retry#IF_NOT_APPLIED}). A body that can be sent only once is not sent
     * again.
     */
    private boolean isRetried(ConductorClientRequest req) {
        return req.getRetry() != ConductorClientRequest.Retry.NEVER
                && (req.getBody() == null || retransmitRequestBodies);
    }

    /** What a failed attempt says about the request: whether the server applied it. */
    private enum Outcome {
        /** The server did not get the request, or its answer says that it did not apply it. */
        NOT_APPLIED,
        /** The request went out and the server gave no answer: it can have applied the request. */
        UNKNOWN,
        /** The server answered: another attempt gets the same answer. */
        ANSWERED
    }

    /**
     * Not applied: the connection was not made, or the server answered 408, 425 or 429, or 503 with
     * a {@code Retry-After} header, as a Conductor server sends when it cannot take a request
     * now. Unknown: the
     * connection was made and no answer came (a timeout, a connection that broke), or a proxy
     * answered 502, 504, or 503 with no {@code Retry-After}, which it does when the server behind
     * it gave no answer in time or a bad one. Any other answer is the server's answer.
     */
    private static Outcome outcome(ConductorClientException e, boolean connected) {
        return switch (e.getStatus()) {
            case 0 -> !(e.getCause() instanceof IOException) ? Outcome.ANSWERED
                    : connected ? Outcome.UNKNOWN : Outcome.NOT_APPLIED;
            case 408, 425, 429 -> Outcome.NOT_APPLIED;
            case 503 -> saysWhenToComeBack(e) ? Outcome.NOT_APPLIED : Outcome.UNKNOWN;
            case 502, 504 -> Outcome.UNKNOWN;
            default -> Outcome.ANSWERED;
        };
    }

    /** Whether the answer has a {@code Retry-After} header. */
    private static boolean saysWhenToComeBack(ConductorClientException e) {
        Map<String, List<String>> headers = e.getResponseHeaders();
        return headers != null && headers.keySet().stream().anyMatch("Retry-After"::equalsIgnoreCase);
    }

    /**
     * A request is sent again when the server did not apply it. When that is not known, only a
     * request that says it can be repeated then ({@link
     * ConductorClientRequest.Retry#ALSO_IF_UNKNOWN}) is sent again.
     */
    private static boolean isWorthAnotherTry(ConductorClientException e, boolean connected, boolean alsoWhenUnknown) {
        return switch (outcome(e, connected)) {
            case NOT_APPLIED -> true;
            case UNKNOWN -> alsoWhenUnknown;
            case ANSWERED -> false;
        };
    }

    /**
     * Whether a failed request was refused: the server answered, with a 4xx that sending the request
     * again will not change. Not a 408, 425 or 429, and not a failure with no answer.
     */
    public static boolean isRefusal(RuntimeException e) {
        return e instanceof ConductorClientException answered && answered.getStatus() >= 400
                && answered.getStatus() < 500 && outcome(answered, true) == Outcome.ANSWERED;
    }

    /** A GET of JSON: {@code client.get("/metadata/taskdefs", null, new TypeReference<>() {})}. */
    public <T> T get(String path, Map<String, String> queryParams, TypeReference<T> type) {
        ConductorClientRequest.Builder request =
                ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET).path(path);
        if (queryParams != null) {
            queryParams.forEach(request::addQueryParam);
        }
        ConductorClientResponse<T> response = execute(request.build(), type);
        return response == null ? null : response.getData();
    }

    /** A POST of a JSON body, answered with JSON read as {@code type}. */
    public <T> T post(String path, Object body, TypeReference<T> type) {
        ConductorClientResponse<T> response = execute(ConductorClientRequest.builder()
                .method(ConductorClientRequest.Method.POST).path(path).body(body).build(), type);
        return response == null ? null : response.getData();
    }

    /** A PUT of a JSON body. */
    public void put(String path, Object body) {
        execute(ConductorClientRequest.builder().method(ConductorClientRequest.Method.PUT).path(path).body(body).build());
    }

    private String parameterToString(Object param) {
        if (param == null) {
            return "";
        } else if (param instanceof Collection) {
            StringBuilder b = new StringBuilder();
            for (Object o : (Collection) param) {
                if (b.length() > 0) {
                    b.append(",");
                }
                b.append(o);
            }
            return b.toString();
        }

        return String.valueOf(param);
    }

    private boolean isJsonMime(String mime) {
        String jsonMime = "(?i)^(application/json|[^;/ \t]+/[^;/ \t]+[+]json)[ \t]*(;.*)?$";
        return mime != null && (mime.matches(jsonMime) || mime.equals("*/*"));
    }

    private String urlEncode(String str) {
        return URLEncoder.encode(str, StandardCharsets.UTF_8);
    }

    @SneakyThrows
    private <T> T deserialize(Response response, Type returnType) {
        if (returnType == null) {
            return null;
        }

        String contentType = response.header("Content-Type");

        // Handle binary content type (application/octet-stream) before converting to string
        if (returnType.equals(byte[].class)) {
            byte[] bytes = bodyAsBytes(response);
            if (bytes == null || bytes.length == 0) {
                return null;
            }
            // noinspection unchecked
            return (T) bytes;
        }

        String body = bodyAsString(response);
        if (body == null || "".equals(body)) {
            return null;
        }

        if (contentType == null || isJsonMime(contentType)) {
            // This is hacky. It's required because Conductor's API is returning raw strings
            // as JSON
            if (returnType.equals(String.class)) {
                // noinspection unchecked
                return (T) body;
            }

            JavaType javaType = objectMapper.getTypeFactory().constructType(returnType);
            return objectMapper.readValue(body, javaType);
        } else if (returnType.equals(String.class)) {
            // noinspection unchecked
            return (T) body;
        }

        throw new ConductorClientException(
                "Content type \"" + contentType + "\" is not supported for type: " + returnType,
                response.code(),
                response.headers().toMultimap(),
                body);
    }

    @Nullable
    private String bodyAsString(Response response) {
        if (response.body() == null) {
            return null;
        }

        try {
            return response.body().string();
        } catch (IOException e) {
            throw new ConductorClientException(response.message(),
                    e,
                    response.code(),
                    response.headers().toMultimap());
        }
    }

    @Nullable
    private byte[] bodyAsBytes(Response response) {
        if (response.body() == null) {
            return null;
        }

        try {
            return response.body().bytes();
        } catch (IOException e) {
            throw new ConductorClientException(response.message(),
                    e,
                    response.code(),
                    response.headers().toMultimap());
        }
    }

    @SneakyThrows
    private RequestBody serialize(String contentType, @NotNull Object body) {
        if (contentType.equals("application/octet-stream") && body instanceof byte[]) {
            return RequestBody.create((byte[]) body, MediaType.parse(contentType));
        }
        // Accept JSON-like media types as before
        if (isJsonMime(contentType)) {
            String content;
            if (body instanceof String) {
                content = (String) body; // preserve raw string when caller intentionally passes one
            } else {
                content = objectMapper.writeValueAsString(body);
            }
            return RequestBody.create(content, MediaType.parse(contentType));
        }
        // New: allow plain text (and any text/*) bodies without forcing JSON
        // serialization
        if (contentType.startsWith("text/")) {
            String content = (body instanceof String) ? (String) body : String.valueOf(body);
            return RequestBody.create(content, MediaType.parse(contentType));
        }
        // Existing behavior for unsupported non-JSON, non-text types
        throw new ConductorClientException("Content type \"" + contentType + "\" is not supported");
    }

    protected <T> T handleResponse(Response response, Type returnType) {
        if (!response.isSuccessful()) {
            String respBody = bodyAsString(response);
            try {
                ConductorClientException exception = objectMapper.readValue(respBody, ConductorClientException.class);
                exception.setStatus(response.code());
                // the answer's headers too: a Retry-After says the server did not apply the request
                exception.setResponseHeaders(response.headers().toMultimap());
                throw exception;
            } catch (JacksonException jpe) {
                // Ignore
            }
            throw new ConductorClientException(response.message(),
                    response.code(),
                    response.headers().toMultimap(),
                    respBody);
        }

        try {
            if (returnType == null || response.code() == 204) {
                return null;
            } else {
                return deserialize(response, returnType);
            }
        } finally {
            if (response.body() != null) {
                response.body().close();
            }
        }
    }

    protected Request buildRequest(String method,
            String path,
            List<Param> pathParams,
            List<Param> queryParams,
            Map<String, String> headers,
            Object body) {
        return buildRequest(method, path, pathParams, queryParams, headers, body, null);
    }

    protected Request buildRequest(String method,
            String path,
            List<Param> pathParams,
            List<Param> queryParams,
            Map<String, String> headers,
            Object body,
            PayloadKind payloadKind) {
        final HttpUrl url = buildUrl(replacePathParams(path, pathParams), queryParams);
        final Request.Builder requestBuilder = new Request.Builder().url(url);
        processHeaderParams(requestBuilder, addHeadersFromProviders(method, path, headers));
        RequestBody reqBody = requestBody(method, getContentType(headers), body);
        requestBuilder.tag(PathTemplateTag.class, new PathTemplateTag(path));
        if (payloadKind != null) {
            // Read by ApiClientMetricsOkHttpInterceptor at wire time.
            requestBuilder.tag(PayloadKind.class, payloadKind);
        }
        return requestBuilder.method(method, reqBody).build();
    }

    private Map<String, String> addHeadersFromProviders(String method, String path, Map<String, String> headers) {
        if (headerSuppliers.isEmpty()) {
            return headers;
        }

        Map<String, String> all = new HashMap<>();
        for (HeaderSupplier supplier : headerSuppliers) {
            all.putAll(supplier.get(method, path));
        }
        // request headers take precedence
        all.putAll(headers);
        return all;
    }

    @NotNull
    private static String getContentType(Map<String, String> headerParams) {
        String contentType = headerParams.get("Content-Type");
        if (contentType == null) {
            contentType = "application/json";
        }

        return contentType;
    }

    private String replacePathParams(String path, List<Param> pathParams) {
        for (Param param : pathParams) {
            path = path.replace("{" + param.name() + "}", urlEncode(param.value()));
        }

        return path;
    }

    @Nullable
    private RequestBody requestBody(String method, String contentType, Object body) {
        if (!HttpMethod.permitsRequestBody(method)) {
            return null;
        }

        RequestBody requestBody;
        if (body == null && "DELETE".equals(method)) {
            return null;
        } else if (body == null) {
            requestBody = RequestBody.create("", MediaType.parse(contentType));
        } else {
            requestBody = serialize(contentType, body);
        }

        return retransmitRequestBodies ? requestBody : oneShot(requestBody);
    }

    // Wraps a request body so OkHttp will not retransmit it on a retried connection.
    private static RequestBody oneShot(RequestBody delegate) {
        return new RequestBody() {
            @Override
            public MediaType contentType() {
                return delegate.contentType();
            }

            @Override
            public long contentLength() throws IOException {
                return delegate.contentLength();
            }

            @Override
            public void writeTo(@NotNull BufferedSink sink) throws IOException {
                delegate.writeTo(sink);
            }

            @Override
            public boolean isDuplex() {
                return delegate.isDuplex();
            }

            // isOneShot() == true means: never re-send a body that was already transmitted.
            @Override
            public boolean isOneShot() {
                return true;
            }
        };
    }

    private HttpUrl buildUrl(String path, List<Param> queryParams) {
        HttpUrl.Builder urlBuilder = Objects.requireNonNull(HttpUrl.parse(basePath + path))
                .newBuilder();
        for (Param param : queryParams) {
            urlBuilder.addQueryParameter(param.name(), param.value());
        }

        return urlBuilder.build();
    }

    private void processHeaderParams(Request.Builder requestBuilder, Map<String, String> headers) {
        for (Entry<String, String> header : headers.entrySet()) {
            requestBuilder.header(header.getKey(), parameterToString(header.getValue()));
        }
    }

    @SneakyThrows
    private static void unsafeClient(OkHttpClient.Builder okhttpClientBuilder) {
        LOGGER.warn(
                "Unsafe client - Disabling SSL certificate validation is dangerous and should only be used in development environments");
        // Create a trust manager that does not validate certificate chains
        final TrustManager[] trustAllCerts = new TrustManager[] {
                new X509TrustManager() {
                    @Override
                    public void checkClientTrusted(X509Certificate[] chain, String authType) {
                    }

                    @Override
                    public void checkServerTrusted(X509Certificate[] chain, String authType) {
                    }

                    @Override
                    public X509Certificate[] getAcceptedIssuers() {
                        return new X509Certificate[] {};
                    }
                }
        };
        final SSLContext sslContext = SSLContext.getInstance("SSL");
        sslContext.init(null, trustAllCerts, new SecureRandom());
        // Creates a ssl socket factory with our all-trusting manager
        final javax.net.ssl.SSLSocketFactory sslSocketFactory = sslContext.getSocketFactory();
        okhttpClientBuilder.sslSocketFactory(sslSocketFactory, (X509TrustManager) trustAllCerts[0]);
        okhttpClientBuilder.hostnameVerifier((hostname, session) -> true);
    }

    // TODO review this - not sure if it's working 2024-08-07
    private void trustCertificates(OkHttpClient.Builder okhttpClientBuilder) throws GeneralSecurityException {
        CertificateFactory certificateFactory = CertificateFactory.getInstance("X.509");
        Collection<? extends Certificate> certificates = certificateFactory.generateCertificates(sslCaCert);
        if (certificates.isEmpty()) {
            throw new IllegalArgumentException("expected non-empty set of trusted certificates");
        }
        KeyStore caKeyStore = newEmptyKeyStore(null);
        int index = 0;
        for (Certificate certificate : certificates) {
            String certificateAlias = "ca" + index++;
            caKeyStore.setCertificateEntry(certificateAlias, certificate);
        }

        TrustManagerFactory trustManagerFactory = TrustManagerFactory
                .getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagerFactory.init(caKeyStore);
        TrustManager[] trustManagers = trustManagerFactory.getTrustManagers();
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(keyManagers, trustManagers, new SecureRandom());
        okhttpClientBuilder.sslSocketFactory(sslContext.getSocketFactory(), (X509TrustManager) trustManagers[0]);
    }

    private KeyStore newEmptyKeyStore(char[] password) throws GeneralSecurityException {
        try {
            KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
            keyStore.load(null, password);
            return keyStore;
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private <T> ConductorClientResponse<T> execute(Call call, Type returnType) {
        try {
            Response response = call.execute();
            T data = handleResponse(response, returnType);
            return new ConductorClientResponse<>(response.code(), response.headers().toMultimap(), data);
        } catch (IOException e) {
            throw new ConductorClientException(e);
        }
    }

    public static class Builder<T extends Builder<T>> {
        private final OkHttpClient.Builder okHttpClientBuilder = new OkHttpClient.Builder();
        private String basePath = "http://localhost:8080/api";
        private boolean verifyingSsl = true;
        private InputStream sslCaCert;
        private KeyManager[] keyManagers;
        private long connectTimeout = -1;
        private long readTimeout = -1;
        private long writeTimeout = -1;
        private long callTimeout = -1;
        private Proxy proxy;
        private ConnectionPoolConfig connectionPoolConfig;
        private Supplier<ObjectMapper> objectMapperSupplier = () -> new ObjectMapperProvider().getObjectMapper();
        private final List<HeaderSupplier> headerSuppliers = new ArrayList<>();
        MetricsCollector metricsCollector;
        private boolean retransmitRequestBodies = true;
        private long[] retryWaitsMillis = {2000, 4000, 8000};

        private boolean useEnvVariables = false;

        /**
         * How long to wait before each further attempt of a request, in milliseconds: as many more
         * attempts as there are waits. By default three, after 2, 4 and 8 seconds; none to send
         * every request once. Only a request that says so is sent again.
         *
         * <ul>
         *   <li>A request that a repeat can change the result of ({@link
         *       ConductorClientRequest.Retry#IF_NOT_APPLIED}) is sent again only when the server did not
         *       apply it: the connection was not made, or the server answered 408, 425 or 429, or
         *       503 with a {@code Retry-After} header. Of the workflow client, resuming and
         *       terminating an execution; of a native workflow's handle, completing a task.
         *   <li>A request that is safe to repeat ({@link
         *       ConductorClientRequest.Retry#ALSO_IF_UNKNOWN}) is also sent again when it is
         *       not known whether the server applied it: the request went out and no answer came (a
         *       timeout, a connection that broke), or a proxy answered 502, 504, or 503 with no
         *       {@code Retry-After}. Of the workflow client, reading an execution, searching, and
         *       pausing an execution; of a native workflow's handle, sending a signal or an update,
         *       which the workflow applies once for each id.
         * </ul>
         *
         * <p>These are the attempts of this client. OkHttp can also send a request again on its own
         * when a pooled connection breaks, and the caller then sees no failure. {@link
         * #retransmitRequestBodies} stops that only for a request with a body, so not for a DELETE,
         * such as the one that terminates an execution. At worst a call
         * takes every attempt's timeout and every wait: with the defaults, four attempts and 14
         * seconds of waits, so a read against a server that never answers within a 10 second read
         * timeout takes 54 seconds.
         */
        public T retryWaits(long... millis) {
            for (long wait : millis) {
                if (wait < 0) {
                    throw new IllegalArgumentException("a wait before another attempt cannot be negative: " + wait);
                }
            }
            this.retryWaitsMillis = millis.clone();
            return self();
        }

        protected T self() {
            // noinspection unchecked
            return (T) this;
        }

        public T basePath(String basePath) {
            this.basePath = basePath;
            return self();
        }

        public T verifyingSsl(boolean verifyingSsl) {
            this.verifyingSsl = verifyingSsl;
            return self();
        }

        public T sslCaCert(InputStream sslCaCert) {
            this.sslCaCert = sslCaCert;
            return self();
        }

        public T keyManagers(KeyManager[] keyManagers) {
            this.keyManagers = keyManagers;
            return self();
        }

        public T connectTimeout(long connectTimeout) {
            this.connectTimeout = connectTimeout;
            return self();
        }

        public T readTimeout(long readTimeout) {
            this.readTimeout = readTimeout;
            return self();
        }

        public T writeTimeout(long writeTimeout) {
            this.writeTimeout = writeTimeout;
            return self();
        }

        public T callTimeout(long callTimeout) {
            this.callTimeout = callTimeout;
            return self();
        }

        public T proxy(Proxy proxy) {
            this.proxy = proxy;
            return self();
        }

        /**
         * Pass {@code false} to mark request bodies one-shot, opting in to the protection: once
         * transmission of a body has begun, it is never sent again on a retried connection. This
         * also stops OkHttp replaying the request on 307/308 redirects, 408 responses and 421
         * misdirected-request responses (301/302/303 are unaffected, since those convert to a
         * bodyless GET). A blocked 307/308 surfaces as a {@link ConductorClientException}
         * carrying that status code rather than a transparent redirect, since
         * {@link ConductorClient#handleResponse} treats 3xx as unsuccessful. Defaults to
         * {@code true}, OkHttp's stock retransmit/replay behaviour.
         */
        public T retransmitRequestBodies(boolean retransmitRequestBodies) {
            this.retransmitRequestBodies = retransmitRequestBodies;
            return self();
        }

        public T connectionPoolConfig(ConnectionPoolConfig config) {
            this.connectionPoolConfig = config;
            return self();
        }

        /**
         * Use it to apply additional custom configurations to the OkHttp3 client. E.g.:
         * add an interceptor.
         *
         * @param configurer
         * @return
         */
        public T configureOkHttp(Consumer<OkHttpClient.Builder> configurer) {
            configurer.accept(this.okHttpClientBuilder);
            return self();
        }

        /**
         * Use it to supply a custom ObjectMapper.
         *
         * @param objectMapperSupplier
         * @return
         */
        public T objectMapperSupplier(Supplier<ObjectMapper> objectMapperSupplier) {
            this.objectMapperSupplier = objectMapperSupplier;
            return self();
        }

        public T addHeaderSupplier(HeaderSupplier headerSupplier) {
            this.headerSuppliers.add(headerSupplier);
            return self();
        }

        /**
         * Attach a {@link MetricsCollector} to the client. The collector's
         * {@link ApiClientMetrics} will be wired as an OkHttp interceptor
         * automatically.
         *
         * <p>Downstream clients ({@code TaskClient}, {@code WorkflowClient},
         * {@code TaskRunnerConfigurer}) will auto-register as event listeners
         * when constructed with this client.
         */
        public T withMetricsCollector(MetricsCollector metricsCollector) {
            this.metricsCollector = metricsCollector;
            return self();
        }

        protected List<HeaderSupplier> headerSupplier() {
            return headerSuppliers;
        }

        public T useEnvVariables(boolean useEnvVariables) {
            this.useEnvVariables = useEnvVariables;
            return self();
        }

        protected boolean isUseEnvVariables() {
            return this.useEnvVariables;
        }

        public ConductorClient build() {
            if (useEnvVariables) {
                applyEnvVariables();
            }
            return new ConductorClient(this);
        }

        protected void validateAndAssignDefaults() {
            if (StringUtils.isBlank(basePath)) {
                throw new IllegalArgumentException("basePath cannot be blank");
            }

            if (basePath.endsWith("/")) {
                basePath = basePath.substring(0, basePath.length() - 1);
            }
        }

        /**
         * Resolves the server base path from environment: {@code CONDUCTOR_SERVER_URL}
         * → {@code http://localhost:8080/api}.
         * Blank values are treated as unset. The resolved URL is normalized to end in
         * {@code /api}, so both {@code http://host:8080} and {@code http://host:8080/api}
         * forms are accepted.
         */
        protected void applyEnvVariables() {
            String serverUrl = envOrDefault("CONDUCTOR_SERVER_URL", null);
            this.basePath(normalizeServerUrl(serverUrl));
        }

        /** Env seam so tests can exercise resolution without mutating process env. */
        protected String getEnv(String name) {
            return System.getenv(name);
        }

        /** An exported-but-blank variable never clobbers the fallback chain. */
        protected final String envOrDefault(String name, String defaultValue) {
            String value = getEnv(name);
            return value != null && !value.trim().isEmpty() ? value.trim() : defaultValue;
        }

        /** Strip trailing {@code /} and any {@code /api} suffix, then re-append {@code /api}. */
        private static String normalizeServerUrl(String url) {
            String s = (url != null ? url : DEFAULT_SERVER_API_URL).stripTrailing();
            while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
            if (s.endsWith("/api")) s = s.substring(0, s.length() - 4);
            while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
            return s + "/api";
        }

        private static final String DEFAULT_SERVER_API_URL = "http://localhost:8080/api";
    }

    /**
     * Marker tag attached to outbound OkHttp requests so the metrics
     * interceptor can read a bounded-cardinality URI label (the path
     * template, e.g. {@code "/workflow/{workflowId}"}) instead of the
     * resolved URL which contains per-request IDs.
     *
     * <p>Uses a dedicated class rather than {@code String.class} so the
     * tag slot does not collide with user-installed interceptors that may
     * use {@code request.tag(String.class)} for their own purposes.
     */
    public static final class PathTemplateTag {
        private final String path;
        public PathTemplateTag(String path) { this.path = path; }
        public String path() { return path; }
    }

    /**
     * Lightweight OkHttp interceptor that delegates to {@link ApiClientMetrics}.
     * Lives in {@code conductor-client} so we don't need a dependency on the
     * {@code conductor-client-metrics} module just for the builder integration.
     * Safe to use with {@link ApiClientMetrics#NOOP}.
     */
    static final class ApiClientMetricsOkHttpInterceptor implements Interceptor {
        private final ApiClientMetrics metrics;

        ApiClientMetricsOkHttpInterceptor(ApiClientMetrics metrics) {
            this.metrics = metrics == null ? ApiClientMetrics.NOOP : metrics;
        }

        @Override
        public Response intercept(Chain chain) throws IOException {
            Request request = chain.request();
            long startNanos = System.nanoTime();
            Response response = null;
            try {
                response = chain.proceed(request);
                return response;
            } catch (IOException e) {
                throw e;
            } finally {
                long elapsedNanos = System.nanoTime() - startNanos;
                try {
                    String method = request.method();
                    PathTemplateTag tag = request.tag(PathTemplateTag.class);
                    String uri = tag != null ? tag.path() : request.url().encodedPath();
                    int status = response != null ? response.code() : 0;
                    metrics.recordRequest(method, uri, status,
                            java.time.Duration.ofNanos(elapsedNanos));
                    recordPayloadSizeIfTagged(request);
                } catch (Throwable ignored) {
                }
            }
        }

        private void recordPayloadSizeIfTagged(Request request) {
            PayloadKind kind = request.tag(PayloadKind.class);
            if (kind == null || request.body() == null) {
                return;
            }
            long len;
            try {
                len = request.body().contentLength();
            } catch (IOException e) {
                return;
            }
            if (len < 0) {
                return;
            }
            kind.recordSize(metrics, len);
        }
    }
}
