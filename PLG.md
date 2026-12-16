# PLG: JWT Pre-Auth and Regional Routing

**Jira:** CCOR-13862  
**Scope:** Java SDK (`OrkesAuthentication`, `TokenRefreshInterceptor`, `ApiClient`)

## What changes and why

Orkes PLG deployments use the User Service as an OAuth2 authorization server. SDKs
must exchange their API key for a short-lived JWT at startup and route all subsequent
requests to the regional endpoint returned by that exchange.

Non-PLG (self-hosted / existing Orkes Cloud) deployments are unaffected. The old
`POST /token` path and `X-Authorization` header remain the default.

## Auth exchange

```
POST <serverUrl>/oauth2/token
Content-Type: application/x-www-form-urlencoded

grant_type=client_credentials&client_id=<keyId>&client_secret=<keySecret>
```

Response:
```json
{
  "access_token": "<JWT>",
  "token_type":   "Bearer",
  "expires_in":   600,
  "endpoint":     "https://us-east.orkes.io"
}
```

The `endpoint` field is the PLG signal. If absent, fall back to the existing flow.

## SDK behaviour after a successful PLG exchange

| Concern | Before | After |
|---|---|---|
| Token endpoint | `POST /token` (JSON body) | `POST /oauth2/token` (form) |
| Auth header | `X-Authorization: <token>` | `Authorization: Bearer <JWT>` |
| Base URL | fixed at init | updated to `endpoint` from response |
| Token TTL | 45 min | 8 min (tokens expire in 10 min) |
| Refresh trigger | cache TTL | cache TTL + 401 retry |

## Flow

```
SDK init(keyId, keySecret, serverUrl)
    │
    ▼
POST serverUrl/oauth2/token  [client_credentials]
    │
    ├─ response has endpoint ──► PLG mode
    │       baseUrl  ← endpoint
    │       header   ← Authorization: Bearer <access_token>
    │       refresh  ← every ~8 min
    │
    └─ no endpoint / 404 ──────► existing mode (no change)
            baseUrl  ← serverUrl
            header   ← X-Authorization: <token>
            refresh  ← every 45 min
```

## Files to change

- `OrkesAuthentication` — try `/oauth2/token`; on success store `endpoint`, flip
  header name, set 8-min refresh; on 404 fall back to `/token` unchanged.
- `TokenRefreshInterceptor` — handle `Authorization` header alongside existing
  `X-Authorization` for the stale-token 401 retry.
- `ApiClient` (or `OrkesClients`) — after pre-auth, if PLG mode, rebuild the
  `ConductorClient` base URL to `endpoint`.

## Out of scope

- Other SDKs (tracked separately under CCOR-13862).
- Token introspection or JWKS verification in the SDK (Conductor does that server-side).
- Refresh token rotation (application credentials do not receive refresh tokens).
