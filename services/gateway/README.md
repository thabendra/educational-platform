# gateway

## What the service does

The one public entry for API traffic (A-20). Every request from the web app goes through it: the gateway gives it a
request id, removes headers clients may not set, applies the shared limits, CORS and security headers, and sends it to
the service that owns the route. No other service is reachable from outside the cluster. Spring Cloud Gateway on
WebFlux; no database.

## Its specs

- `sparta-spec/backend/02-gateway/GW-01-routing.yml` (routing, headers, limits, the Ingress)
- GW-02 (JWT check), GW-03 (rate limits) and GW-04 (the chat WebSocket and the notification stream).

## How to run it locally

```bash
./gradlew :services:gateway:bootRun
curl localhost:8081/actuator/health/readiness
```

Tests: `./gradlew :services:gateway:check` (tests, coverage ≥ 70 %, locked versions).

On kind: `deploy/local/scripts/deploy.sh gateway`, then `curl -i http://localhost:8080/...`.

## Settings it reads

The shared `sparta.service.*` settings and the `gateway.*` settings of `contracts/config/config-catalogue.yaml`
(read as `sparta.gateway.*`), with their defaults there. They are used from GW-01's later steps on.

| Setting | Environment variable | Default | Used for |
|---------|----------------------|---------|----------|
| gateway.timeout-ms | SPARTA_GATEWAY_TIMEOUT_MS | 10000 | the response timeout of a route |
| gateway.max-body-bytes | SPARTA_GATEWAY_MAX_BODY_BYTES | 1048576 | the request body limit |
| gateway.cors.allowed-origins | SPARTA_GATEWAY_CORS_ALLOWED_ORIGINS | see the catalogue | CORS |
| gateway.trusted-proxy-hops | SPARTA_GATEWAY_TRUSTED_PROXY_HOPS | 1 | the client IP from X-Forwarded-For |
| gateway.rate-limit.redis-timeout-ms | SPARTA_GATEWAY_RATE_LIMIT_REDIS_TIMEOUT_MS | 50 | one Gateway Redis check |
| gateway.rate-limit.per-user-per-min | SPARTA_GATEWAY_RATE_LIMIT_PER_USER_PER_MIN | 100 | every bearer route, per user |
| gateway.rate-limit.per-ip-public-per-min | SPARTA_GATEWAY_RATE_LIMIT_PER_IP_PUBLIC_PER_MIN | 60 | every public route, per IP |

The routes' own limits are the settings that `deploy/gateway/routes.generated.yaml` names under `limits` (for example
`account.signup.per-ip-per-min`, `account.login.per-ip-per-min`, `video.stream.per-user-per-min`). They are read once
at start-up: a missing one, or 0, stops the start.

Secrets: `gateway-redis` (the Gateway Redis password, `SPRING_DATA_REDIS_PASSWORD`).

## Rate limits (GW-03)

```
request → token check → RateLimitFilter → route
                          │  the route's buckets: ip:<ip or /64>, u:<userId>, op:<routeId>:<ip|user|path value>
                          ▼
                 one Lua call in Gateway Redis (sliding window of 60 s, two minute counters per bucket)
                 all buckets fit → counted in all; RateLimit-Limit / RateLimit-Remaining of the tightest
                 one is full     → counted in none; 429 RATE_LIMITED, Retry-After, details.retryAfterSec
```

- Every gateway pod shares the counts. The JWKS and CORS preflights are never counted.
- Gateway Redis unreachable (50 ms timeout): each pod counts in its own memory with the same numbers. It is never
  unlimited, but up to pods × the limit gets through. After 5 failures in a row, Redis is not tried for 30 s. The gauge
  `gateway_rate_limit_fallback` is 1 meanwhile, and `gateway.rate_limit_fallback` is logged at most once a minute.
- A refusal counts in `gateway_rate_limited_total{routeId, bucket}` and logs `gateway.rate_limited`, at most once per
  bucket a minute, with the userId or `clientIpHash`, never the IP.

## The chat socket and the notification stream (GW-04)

```
GET /v1/chat/ws (Upgrade: websocket, public)      GET /v1/notifications/stream (text/event-stream, bearer)
  any query string → 400 FIELD_INVALID (no token in a URL), before the token check, the limits and any upgrade
  ChatSocketProxy: connect to Chat, then          EventStreamFilter: count the stream while it flows
  upgrade the browser; frames both ways           events pass at once (X-Accel-Buffering: no, never gzip)
  no time limit on either; the ALB idle timeout is 120 s, and Chat (25 s) and Notification (20 s) ping within it
```

- The chat socket carries no token: Chat reads it in the first message (CHT-08). The Origin header goes on to Chat,
  which closes other origins with 1008. Frames up to 64 KB pass; Chat's own limit is 8 KB (close 1009).
- Chat's close codes pass as they are (1012 restarting too). Chat with no ready pod is 503 SERVICE_UNAVAILABLE before
  any upgrade.
- The stream gets X-User-Id, X-Role, X-Token-Exp and Last-Event-ID; Notification ends it at X-Token-Exp.
- Shutdown (a rolling update, after the preStop wait): new sockets and streams get 503, open sockets get 1001 (going
  away) on both sides, and streams end. The browsers reconnect through another pod and catch up.
- Metrics: `gateway_open_websockets`, `gateway_open_sse`, `gateway_stream_closed_total{route,
  reason=client|upstream|shutdown}`. Logs: `gateway.stream_opened` DEBUG, `gateway.stream_closed` INFO (route,
  requestId, durationSec, reason); never a frame, an event or a token.
- `GatewayRealtimeTest` holds a socket and a stream 70 s; `GW04_HOLD_SEC=600 ./gradlew :services:gateway:test
  --tests '*GatewayRealtimeTest'` holds them the spec's 10 minutes.

Load tests on kind (AC-7, AC-8), run by hand, never by CI. They need the gateway on kind, kubectl and Node 22+:

```bash
services/gateway/load/realtime-load.sh restart   # 200 sockets, kubectl rollout restart: each gets 1001, back in ≤ 30 s
services/gateway/load/realtime-load.sh idle      # 5,000 sockets for 10 min, ping every 25 s: no error, memory in limit
```

Chat isn't built yet, so the script puts an echo server (`load/echo.mjs` on `node:24-alpine`, `load/echo-chat.yaml`)
in its place as the Deployment and Service `chat`, under Chat's mesh and network rules. It refuses to run when a real
`chat` Deployment exists. It raises the gateway's per-IP public limit for the test, because every socket comes from
one machine. On exit, also after a failure or Ctrl-C, it deletes the echo and puts the limit back. Without
metrics-server, the memory check is "no gateway container restarted or was OOMKilled".

## The Ingress

`chart/templates/ingress.yaml` is the cluster's only Ingress: ingress-nginx on kind (`secrets.mode: local`), the ALB
on AWS (`secrets.mode: aws`, with `ingress.aws.host`, `certificateArn` and `wafAclArn` from terraform output; the chart
refuses to render without them). `chart/ci-aws.yaml` holds stand-ins for them, for the chart check in CI only.

## Contracts it serves and calls

- Serves: every operation of `contracts/openapi/*.yaml`, `POST /v1/graphql`, the chat WebSocket and the notification
  stream (`contracts/asyncapi/chat-websocket.yaml`, `notification-sse.yaml`), by routing them
  (`deploy/gateway/routes.generated.yaml`).
- Calls: account, video, graphql, chat and notification on their HTTP port (`deploy/platform/allowed-calls.yaml`).

## Owner

The platform team.
