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
package io.orkes.conductor.client.http;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.client.exception.ConductorClientException;
import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.client.http.HeaderSupplier;

import io.orkes.conductor.client.model.GenerateTokenRequest;
import io.orkes.conductor.client.model.TokenResponse;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;

public class OrkesAuthentication implements HeaderSupplier {

    public static final String PROP_TOKEN_REFRESH_INTERVAL = "CONDUCTOR_SECURITY_TOKEN_REFRESH_INTERVAL";
    private static final Logger LOGGER = LoggerFactory.getLogger(OrkesAuthentication.class);
    private static final String TOKEN_CACHE_KEY = "TOKEN";

    // Stop minting after this many consecutive failures.
    private static final int MAX_TOKEN_REFRESH_FAILURES = 5;

    private static final String AUTH_HEADER_PLG = "Authorization";
    private static final String AUTH_HEADER_LEGACY = "X-Authorization";
    private static final String BEARER_PREFIX = "Bearer ";
    // ~8 minutes in PLG mode (server JWT TTL is short-lived).
    private static final long PLG_TOKEN_TTL_SECONDS = 480;

    private volatile Cache<String, String> tokenCache;
    private final String keyId;
    private final String keySecret;
    private final long tokenRefreshInSeconds;
    private final Object refreshLock = new Object();

    // Guarded by refreshLock.
    private int tokenRefreshFailures = 0;
    private long lastTokenRefreshAttempt = 0;
    private volatile boolean authenticationDisabled;

    // PLG/legacy mode is determined on the first mint and is sticky thereafter.
    private volatile boolean modeResolved = false;
    private volatile boolean plgMode = false;
    private volatile String endpoint; // null unless PLG
    private volatile String authHeaderName = AUTH_HEADER_LEGACY;

    private TokenResource tokenResource;

    public OrkesAuthentication(String keyId, String keySecret) {
        this(keyId, keySecret, 0);
    }

    public OrkesAuthentication(String keyId, String keySecret, long tokenRefreshInSeconds) {
        this.keyId = keyId;
        this.keySecret = keySecret;
        this.tokenRefreshInSeconds = getTokenRefreshInSeconds(tokenRefreshInSeconds);
        this.tokenCache = CacheBuilder.newBuilder().expireAfterWrite(this.tokenRefreshInSeconds, TimeUnit.SECONDS).build();
        LOGGER.info("Setting token refresh interval to {} seconds", this.tokenRefreshInSeconds);
    }

    private long getTokenRefreshInSeconds(long tokenRefreshInSeconds) {
        if (tokenRefreshInSeconds == 0) {
            String refreshInterval = System.getenv(PROP_TOKEN_REFRESH_INTERVAL);
            if (refreshInterval == null) {
                refreshInterval = System.getProperty(PROP_TOKEN_REFRESH_INTERVAL);
            }

            if (refreshInterval != null) {
                try {
                    return Integer.parseInt(refreshInterval);
                } catch (Exception ignored) {
                }
            }

            return 2700; // 45 minutes
        }

        return tokenRefreshInSeconds;
    }

    @Override
    public void init(ConductorClient client) {
        this.tokenResource = new TokenResource(client);
        try {
            getToken();
        } catch (Throwable t) {
            LOGGER.error(t.getMessage(), t);
        }
    }

    @Override
    public Map<String, String> get(String method, String path) {
        if (authenticationDisabled || isMintPath(path)) {
            return Map.of();
        }

        String token = getToken();
        return token == null ? Map.of() : Map.of(authHeaderName, wrapBearer(token));
    }

    /** The mint endpoints are never themselves authenticated. */
    private static boolean isMintPath(String path) {
        return "/token".equalsIgnoreCase(path) || "/oauth2/token".equalsIgnoreCase(path);
    }

    /** True once the first exchange detected a regional PLG endpoint. */
    public boolean isPlgMode() {
        return plgMode;
    }

    /** The regional endpoint to route to; {@code null} unless PLG mode. */
    public String getEndpoint() {
        return endpoint;
    }

    /** {@code Authorization} in PLG mode, {@code X-Authorization} in legacy. */
    public String getAuthHeaderName() {
        return authHeaderName;
    }

    /**
     * Refresh the auth header value only if {@code staleValue} still matches the
     * current header value (prevents a thundering herd on 401). Accepts the value
     * WITH any {@code Bearer } prefix and returns the new full header value
     * (re-wrapped with {@code Bearer } in PLG mode), or {@code null} if a fresh
     * value is unavailable.
     */
    public String refreshStaleAuthHeaderValue(String staleValue) {
        String fresh = refreshIfStale(stripBearer(staleValue));
        return fresh == null ? null : wrapBearer(fresh);
    }

    private String wrapBearer(String token) {
        if (token == null) {
            return null;
        }
        if (plgMode) {
            return token.startsWith(BEARER_PREFIX) ? token : BEARER_PREFIX + token;
        }
        return token;
    }

    private static String stripBearer(String value) {
        if (value == null) {
            return null;
        }
        return value.startsWith(BEARER_PREFIX) ? value.substring(BEARER_PREFIX.length()) : value;
    }

    public String getToken() {
        if (authenticationDisabled) {
            return null;
        }

        try {
            return tokenCache.get(TOKEN_CACHE_KEY, this::refreshToken);
        } catch (ExecutionException e) {
            return null;
        } catch (RuntimeException e) {
            if (authenticationDisabled) {
                return null;
            }
            throw e;
        }
    }

    /**
     * Force a token refresh, but only if the current cached token still matches the
     * stale token that produced a 401. Prevents a thundering herd when many worker
     * threads hit the expired token simultaneously.
     *
     * @param staleToken the token value that just produced a 401 response
     * @return a fresh (or already-rotated) token
     */
    public String refreshIfStale(String staleToken) {
        synchronized (refreshLock) {
            if (authenticationDisabled) {
                return null;
            }

            String current = tokenCache.getIfPresent(TOKEN_CACHE_KEY);
            if (current != null && !current.equals(staleToken)) {
                return current; // another thread already rotated it
            }
            try {
                String fresh = refreshToken();
                tokenCache.put(TOKEN_CACHE_KEY, fresh); // resets TTL and unblocks others
                return fresh;
            } catch (RuntimeException e) {
                if (authenticationDisabled) {
                    return null;
                }
                throw e;
            }
        }
    }

    /**
     * Mints a fresh token. Shared by the lazy cache-TTL reload ({@link #getToken()})
     * and the reactive {@link #refreshIfStale(String)} path. After a failure,
     * attempts are spaced by an exponential delay
     * ({@code 2^failures} seconds) and stop entirely once
     * {@link #MAX_TOKEN_REFRESH_FAILURES} consecutive failures are reached. A
     * successful mint resets the failure counter.
     */
    private String refreshToken() {
        synchronized (refreshLock) {
            if (tokenRefreshFailures >= MAX_TOKEN_REFRESH_FAILURES) {
                throw new FatalAuthenticationException("Token refresh has failed " + tokenRefreshFailures
                        + " times. Please check your authentication credentials (CONDUCTOR_AUTH_KEY/"
                        + "CONDUCTOR_AUTH_SECRET). Stopping token refresh attempts.");
            }

            if (tokenRefreshFailures > 0) {
                long backoffMillis = (1L << tokenRefreshFailures) * 1000L; // 2^failures seconds
                long sinceLastAttempt = System.currentTimeMillis() - lastTokenRefreshAttempt;
                if (sinceLastAttempt < backoffMillis) {
                    long remaining = backoffMillis - sinceLastAttempt;
                    throw new ConductorClientException("Token refresh backoff active. Please wait " + remaining
                            + "ms before the next attempt. (Failure count: " + tokenRefreshFailures + ")");
                }
            }

            lastTokenRefreshAttempt = System.currentTimeMillis();

            if (keyId == null || keySecret == null) {
                tokenRefreshFailures++;
                throw new ConductorClientException(
                        "KeyId and KeySecret must be set in order to get an authentication token");
            }

            LOGGER.debug("Refreshing token @ {}", Instant.now());
            try {
                String token = mintToken();
                tokenRefreshFailures = 0;
                return token;
            } catch (RuntimeException e) {
                if (isUnsupportedTokenEndpoint(e)) {
                    authenticationDisabled = true;
                    tokenRefreshFailures = 0;
                    LOGGER.warn("Token endpoint is unavailable (404); disabling key/secret authentication for this client");
                    throw e;
                }
                tokenRefreshFailures++;
                LOGGER.error("Failed to refresh authentication token (attempt {}): {}",
                        tokenRefreshFailures, e.getMessage());
                throw e;
            }
        }
    }

    /**
     * Mints a token, resolving PLG vs legacy mode on the first call. The PLG
     * exchange (POST /oauth2/token, form-encoded client_credentials) is tried
     * first; a 200 carrying a non-blank {@code endpoint} selects PLG mode
     * (regional routing + {@code Authorization: Bearer} header + short TTL).
     * A 404, a 200 without an endpoint, or any oauth2 failure classified as
     * unsupported selects legacy mode (POST /token + {@code X-Authorization}).
     * Once resolved, the mode is sticky for the client's life.
     */
    private String mintToken() {
        if (!modeResolved) {
            try {
                TokenResponse response = tokenResource.generateOAuth2(buildOAuth2FormBody()).getData();
                String regionalEndpoint = response == null ? null : response.getEndpoint();
                if (regionalEndpoint != null && !regionalEndpoint.isBlank()) {
                    // PLG detected: store endpoint, flip header scheme, shorten TTL.
                    this.endpoint = regionalEndpoint;
                    this.plgMode = true;
                    this.authHeaderName = AUTH_HEADER_PLG;
                    rebuildTokenCache(PLG_TOKEN_TTL_SECONDS);
                    this.modeResolved = true;
                    String accessToken = response.getAccessToken();
                    // Seed the freshly-built cache so the outer load doesn't re-mint.
                    tokenCache.put(TOKEN_CACHE_KEY, accessToken);
                    return accessToken;
                }
                // 200 without an endpoint -> legacy.
                this.modeResolved = true;
            } catch (RuntimeException e) {
                if (!isUnsupportedTokenEndpoint(e)) {
                    throw e; // genuine oauth2 failure; retry later, mode not yet resolved
                }
                // 404 / unsupported oauth2 endpoint -> legacy.
                this.modeResolved = true;
            }
        }

        if (plgMode) {
            TokenResponse response = tokenResource.generateOAuth2(buildOAuth2FormBody()).getData();
            return response == null ? null : response.getAccessToken();
        }

        GenerateTokenRequest generateTokenRequest = new GenerateTokenRequest(keyId, keySecret);
        return tokenResource.generate(generateTokenRequest).getData().getToken();
    }

    private String buildOAuth2FormBody() {
        return "grant_type=client_credentials"
                + "&client_id=" + urlEncode(keyId)
                + "&client_secret=" + urlEncode(keySecret);
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private void rebuildTokenCache(long ttlSeconds) {
        this.tokenCache = CacheBuilder.newBuilder()
                .expireAfterWrite(ttlSeconds, TimeUnit.SECONDS)
                .build();
    }

    private boolean isUnsupportedTokenEndpoint(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConductorClientException
                    && ((ConductorClientException) cause).getStatus() == 404) {
                return true;
            }
        }
        return false;
    }
}
