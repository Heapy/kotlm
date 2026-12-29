# kotlm

One OpenAI-compatible inference API for a Codex subscription and an optional paid OpenAI Platform project. Clients use the same base URL (`http://kotlm:8080/v1`) and their own kotlm project key regardless of provider. Only kotlm holds upstream credentials.

## Quick start

```bash
mkdir -p secrets
cp clients.example.json secrets/clients.json
cp .env.example .env
# Replace the example project key and administrator key in the copied files.
docker compose up -d
```

Configure at least one provider. Without credentials the service starts with degraded readiness so you can complete device login.

- **Subscription** — complete [device login](#subscription-authorization) or supply a Codex auth file.
- **OpenAI Platform** — put the API key alone in `secrets/openai_api_key`, set `KOTLM_OPENAI_API_KEY_FILE=/run/kotlm-secrets/openai_api_key` in `.env`, and run `docker compose up -d` again. The file must be readable by container UID 10001. A key also works without a subscription.

**Setting a Platform key enables billable requests for every project by default.** Set `"allowPaid": false` on subscription-only projects before enabling the key. Use a dedicated Platform project for trusted clients. Their kotlm keys share the same upstream permissions and resource namespace.

## Routing

1. Authenticate the project and check its rate limit, daily usage, request size, and configured model allowlist once.
2. Try Codex first for a supported model and request shape. A 401 triggers one OAuth refresh and retry.
3. Use Platform directly for other operations or when Codex credentials are missing. Switch once on exhausted quota (including 429), an expired subscription, a rejected login, an unavailable endpoint or an explicit unsupported model or parameter error. The next eligible request tries Codex again.
4. Never retry a timeout, network failure, 5xx, ordinary validation error, or partially generated response on the paid provider. Early SSE quota errors can switch providers before output begins.

Platform receives the original OpenAI request format, including multipart uploads and Chat messages. Both Chat and Responses force `store: false`. Use stateless history for portable conversations. Provider-specific IDs and encrypted reasoning may be unusable across providers. A model missing from Platform can still fail after fallback.

## Subscription authorization

Tokens live in a file. The proxy reads `KOTLM_STATE_FILE` when it exists; otherwise it reads the `KOTLM_AUTH_FILE` secret and writes only to the state file from then on. This is intentional: the secret is mounted read-only and used for bootstrapping, while the rotated refresh token must survive restarts.

**Log in from the server** (requires `KOTLM_ADMIN_KEY`):

```bash
curl -sX POST -H "Authorization: Bearer $KOTLM_ADMIN_KEY" http://kotlm:8080/auth/device/start
# {"id":"...","userCode":"ABCD-1234","verificationUrl":"https://auth.openai.com/codex/device", ...}
```

Open the link, enter the code, and then poll for completion:

```bash
curl -sX POST -H "Authorization: Bearer $KOTLM_ADMIN_KEY" \
     -H 'Content-Type: application/json' -d '{"id":"..."}' \
     http://kotlm:8080/auth/device/poll
# {"status":"pending","retryAfterSeconds":5} → {"status":"complete","persisted":true}
```

If `persisted` is false, the new token remains usable in memory and the proxy retries the state write. `/health` remains degraded until the token is safely stored.

**Log in by copying a file**: place the Codex CLI `auth.json` at `secrets/codex_auth.json`. Both the flat `{"tokens":{...}}` form and the wrapped `{"providers":{"openai-codex":{...}}}` form are supported. Do not use the copy at the same time as a live Codex CLI session: there is only one refresh token, and the first exchange invalidates the other instance.

Check subscription state with `GET /auth/status` using the administrator key, or use `GET /health` without secrets.

## API

| Route | Purpose |
| --- | --- |
| `POST /v1/responses`, `POST /v1/chat/completions` | Codex first for supported text models, inline images, function calls and structured output. Responses also accepts `web_search`. Platform handles additional features such as remote image URLs. |
| `POST /v1/images/generations`, `POST /v1/images/edits` | Codex first for compatible `gpt-image-2` requests. Multipart edits support PNG, JPEG and WebP. Other models, masks and extra options use Platform. |
| `POST /v1/audio/transcriptions` | Plain `gpt-4o-transcribe` JSON output uses Codex dictation first for WAV, MP3, MP4, WebM and Ogg. Dictation chooses its own underlying model. Other options use Platform. |
| `POST /v1/embeddings`, `/v1/moderations`, `/v1/completions` | Platform |
| `POST /v1/audio/speech`, `/v1/audio/translations`, `/v1/images/variations` | Platform, including binary responses |
| `POST /v1/responses/compact`, `/v1/responses/input_tokens` | Platform |
| `GET /v1/models`, `GET /v1/models/{model}` | Union of the configured Codex catalog and Platform models available to the project, deduplicated by ID |
| `GET /health` | Checks usage state and configured provider coverage for all clients. Does not verify Platform credentials or remaining quota. |
| `GET /live`, `GET /metrics` | Docker liveness and Prometheus metrics |

Send `Authorization: Bearer <project key>` to `/v1/*`. Unlisted routes, including project administration, stored files and batches, are unavailable. Codex backend capabilities depend on the subscription and can change independently of the public API.

Codex requires list input and SSE, so kotlm wraps string input and adapts the result for each client. Codex ignores output ceilings in this proxy. Platform receives the client's original token limit. Use provider billing controls for spending limits.

### Models

For text, kotlm tries the [bundled Codex catalog](src/main/kotlin/io/heapy/kotlm/Config.kt) first and sends other model names to Platform when allowed. `KOTLM_ALLOWED_MODELS` filters both providers. Adding a name outside the catalog makes it eligible only for paid requests. Include any embedding, audio or image models you need. A pinned list requires an explicit model even on routes with upstream defaults.

For Responses and Chat, kotlm applies these [Codex migrations](https://learn.chatgpt.com/docs/models) only when the upgrade target is allowed. Platform keeps the requested model unless the allowlist permits only the upgraded target. Pinning only the original name makes it Platform-only.

| Requested model | Codex model |
| --- | --- |
| `gpt-5.2`, `gpt-5.3-codex`, `gpt-5.5`, `gpt-5.6-sol` | `gpt-6.2-sol` |
| `gpt-5.6-terra` | `gpt-6.1-terra` |
| `gpt-5.4` | `gpt-6-sol` |
| `gpt-5.4-mini`, `gpt-5.3-codex-spark` | `gpt-6-luna` |

### Streaming

Set `stream: true` to receive SSE as generation proceeds. Chat forwards text and function argument deltas. Successful Chat and Completions streams end with `[DONE]`. Set `stream_options.include_usage` to receive the final usage chunk. kotlm requests usage internally even when hiding it from the caller.

On `/v1/responses`, check the terminal event even after HTTP 200. kotlm records usage at `response.completed`, `response.incomplete` or `response.failed` without waiting for the connection to close. Transcription, speech and image streams finish on the provider's final events. When an SSE stream breaks before its terminal event, kotlm sends an in-band error with code `stream_failed`. It never retries a partial answer. Binary speech is relayed as audio bytes arrive.

## Project keys, limits, and budgets

```json
{
  "clients": [
    { "name": "sql-trainer", "key": "…", "allowPaid": false, "requestsPerMinute": 30, "dailyTokens": 300000 },
    { "name": "kotbot", "key": "…", "requestsPerMinute": 60 }
  ]
}
```

- Every project has its own key, making usage attributable and allowing one project to be revoked without affecting the others.
- Client names are trimmed and must be unique; blank names and the reserved name `unknown` are rejected at startup.
- `requestsPerMinute` is a sliding in-memory window that starts fresh after a restart.
- `dailyTokens` is a daily ceiling. Usage is persisted to `KOTLM_USAGE_FILE` and survives restarts; otherwise restarting would reset the limit. Use `0` for no limit.

Usage combines both providers and is recorded after each response. A request can exceed the remaining allowance. Missing usage, interrupted streams, and operations priced by time or image count can incur costs outside this token counter.

State writes use an atomic replacement when the filesystem supports it and fall back to a regular replacement otherwise. A failed daily-usage write is observable through logs, metrics, and `/health`; projects with a daily ceiling are blocked with `usage_state_unavailable` until a retry succeeds. This prevents a restart from silently restoring an older budget.

## Configuration

| Variable | Default | Purpose |
| --- | --- | --- |
| `KOTLM_HOST`, `KOTLM_PORT` | `0.0.0.0`, `8080` | Listening address |
| `KOTLM_CLIENTS_FILE` / `KOTLM_CLIENTS` | — | Project keys as a file or a JSON string; startup fails when neither is provided |
| `KOTLM_ADMIN_KEY` | — | Key for `/auth/*`; device-code login is disabled when absent |
| `KOTLM_OPENAI_API_KEY_FILE` / `KOTLM_OPENAI_API_KEY` | — | Optional paid Platform key. File takes precedence. Restart after rotation. |
| `KOTLM_AUTH_FILE` | `/run/secrets/codex_auth` | Read-only secret file containing tokens |
| `KOTLM_STATE_DIR` | `/var/lib/kotlm` | Directory for `auth.json` and `usage.json`; **must be writable** |
| `KOTLM_STATE_FILE`, `KOTLM_USAGE_FILE` | Derived from `STATE_DIR` | Exact paths when the state directory is unsuitable |
| `KOTLM_ALLOWED_MODELS` | — | Optional comma-separated allowlist for both providers |
| `KOTLM_UPSTREAM_TIMEOUT_SECONDS` | `180` | Provider request timeout |
| `KOTLM_MAX_REQUEST_BYTES` | `67108864` (64 MiB) | Maximum JSON or multipart body size in bytes, from 1 KiB through 128 MiB. Each request body is buffered in memory. |

## Metrics

Use `kotlm_provider_requests_total{client,endpoint,provider,reason}` to distinguish Codex from paid calls. Platform reasons are `platform_only`, `quota`, `auth` and `unsupported`.

Other counters include `kotlm_requests_total{client,endpoint,outcome}`, `kotlm_tokens_total{client,kind}`, `kotlm_upstream_errors_total{code}`, and `kotlm_state_persistence_failures_total{state}`, plus the standard Ktor and JVM metrics.

## Development

```bash
./kotlin test      # build and run tests
./kotlin package   # build/tasks/_kotlm_executableJarJvm/kotlm-jvm-executable.jar
./kotlin run
```

Tests use `MockEngine` for provider requests and a loopback HTTP server to exercise CIO request deadlines. They require no external credentials.

## License

Apache 2.0.
