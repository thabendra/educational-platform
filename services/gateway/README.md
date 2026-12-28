# gateway

## What the service does

The one public entry for API traffic (A-20). Every request from the web app goes through it: the gateway gives it a
request id, removes headers clients may not set, applies the shared limits, CORS and security headers, and sends it to
the service that owns the route. No other service is reachable from outside the cluster. Spring Cloud Gateway on
WebFlux; no database.

## Its specs

- `sparta-spec/backend/02-gateway/GW-01-routing.yml` (routing, headers, limits, the Ingress)
- GW-02 (JWT check) and GW-03 (rate limits); GW-04 (WebSocket and SSE): later.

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

## The Ingress

`chart/templates/ingress.yaml` is the cluster's only Ingress: ingress-nginx on kind (`secrets.mode: local`), the ALB
on AWS (`secrets.mode: aws`, with `ingress.aws.host`, `certificateArn` and `wafAclArn` from terraform output; the chart
refuses to render without them). `chart/ci-aws.yaml` holds stand-ins for them, for the chart check in CI only.

## Contracts it serves and calls

- Serves: every operation of `contracts/openapi/*.yaml`, `POST /v1/graphql`, the chat WebSocket and the notification
  stream, by routing them (the route table comes with GW-01's next step).
- Calls: account, video, graphql, chat and notification on their HTTP port (`deploy/platform/allowed-calls.yaml`).

## Owner

The platform team.
