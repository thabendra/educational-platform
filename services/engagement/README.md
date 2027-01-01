# engagement

The Engagement service: what customers do with people and videos, such as friends, likes, shares and subscriptions
(§5.13, §8.9). It owns those tables and keeps read-only copies of what other services own: people from Account
(`user_copy`) and the AVAILABLE and DELETED videos from Video (`video_copy`), both from ENG-01. Made from the PLT-01
template (`deploy/scripts/new-service.sh engagement`). It has no API yet (ENG-02 brings the first), so its smoke
tests use the management port (`smoke/smoke.sh`).

## What the service does

It answers Find people, friend requests and lists, likes, shares and subscriptions, and sends the counts that Video
and others copy (`engagement.counts`). Until ENG-02 it serves only the platform's endpoints and keeps its copies current.

## Its specs

- `sparta-spec/backend/06-engagement/ENG-01-copy-listeners.yml`: the service from the template (decision D198 a: its
  own `engagement` database, no Redis yet), and `user_copy` and `video_copy` with their listeners and resyncs (below).
- `sparta-spec/backend/06-engagement/ENG-02-find-people.yml`: gRPC FindPeople (below).
- `sparta-spec/backend/06-engagement/ENG-03-friend-request-send.yml`: `friend_pairs` and `user_counters`, and gRPC
  SendFriendRequest (below).
- `sparta-spec/backend/06-engagement/ENG-04-friend-request-answer.yml`: gRPC Accept, Decline and CancelFriendRequest
  (below).
- `sparta-spec/backend/06-engagement/ENG-05-friends-list-remove.yml`: gRPC ListFriends, ListFriendRequests and
  RemoveFriend (below).
- `sparta-spec/backend/06-engagement/ENG-06-grpc-are-friends.yml`: gRPC FriendService/AreFriends for Chat (below).
- `sparta-spec/backend/06-engagement/ENG-07-subscribe.yml`: subscriptions, channel_counters and count_dirty; gRPC
  Subscribe, Unsubscribe, GetSubscriptionStates and ListMySubscriptions (below).
- `sparta-spec/backend/06-engagement/ENG-08-grpc-subscriptions.yml`: gRPC SubscriptionLookupService for Video and
  Notification (below).
- `sparta-spec/backend/06-engagement/ENG-09-like-unlike.yml`: likes and video_counters; gRPC Like, Unlike and
  GetLikeStates, and the hourly purge of unliked rows (below).
- `sparta-spec/backend/06-engagement/ENG-10-liked-list.yml`: gRPC ListLiked, the Liked videos list (below).
- `sparta-spec/backend/06-engagement/ENG-12-share-video.yml`: shares; gRPC ShareVideo and engagement.video_shared
  (below).
- ENG-11, ENG-13 and ENG-14: later.

## The copies (ENG-01)

```
Account ── account.created/renamed/suspended/reactivated/removed ─▶ sparta-engagement--account-events ─▶ user_copy
Video   ── video.published/updated/deleted ───────────────────────▶ sparta-engagement--video-events ───▶ video_copy
resync (start-up if empty, weekly, POST /actuator/resync/<table>): ListAccountsForSync, ListVideosForSync
```

| Table | Group (version column) | Written by | Version |
|---|---|---|---|
| `user_copy` | profile: role, username, first_name, last_name, vendor_name (`version`) | created, renamed | Account's + 1 |
| | status: ACTIVE, SUSPENDED, DELETED (`status_version`) | created, suspended, reactivated, removed | Account's + 1 |
| `video_copy` | video: vendor_id, status AVAILABLE or DELETED, title (`version`) | published, updated, deleted | Video's + 1 |
| | channel: channel_name, every row of the vendor (`channel_name_version`) | published, a vendor's rename | Account's + 1 |

- Every role is copied; an invited vendor is ACTIVE here. DELETED rows stay (they block late events and likes).
- One group per thing an event carries (D199 a): a late suspension is never undone by a newer rename.
- video.published's channelNameVersion is already Account's + 1 (Video's `name_version`), so it is taken as it is
  (D200 a); version 0 means Video had no name yet: none is set. video.updated changes the title of a copied video only.
- Public data only, never email. Metric: `sparta_copy_lag_seconds{copy}` (PLT-06).

## Find people (ENG-02)

```
"joh" ─▶ EngagementService/FindPeople (CUSTOMER only)
  user_copy (the trigram indexes of ENG-01) LEFT JOIN friend_pairs ─▶ at most 20 {card, relation}
```

- The text is trimmed, its runs of spaces made one (D213 a), then 3 to 50 characters counted as a person sees them
  (code points, D210 a), else FIELD_INVALID text. %, _ and \ are escaped: they match themselves.
- Part of the username or of the full name, capital letters ignored; only ACTIVE customers, never the searcher. The
  WHERE repeats the partial indexes' expressions and condition, so they are used (a test checks the plan).
- Order: the exact username, usernames starting with the text, the better similarity of username and full name
  (D211 a), username A–Z. At most 20, no paging.
- The relation in the same statement (D212 a): no row or DECLINED NONE, PENDING REQUEST_SENT or REQUEST_RECEIVED by
  who asked, FRIENDS FRIENDS.
- The text is never logged (it can be a name). Metric: `engagement_find_people_seconds`.

## Friend requests (ENG-03)

```
GraphQL sendFriendRequest ─▶ EngagementService/SendFriendRequest (CUSTOMER only)
  one transaction: friend_pairs row (lo, hi) FOR UPDATE ─▶ user_counters ─▶ outbox engagement.friend_requested
                                                                        └▶ sparta-engagement-events ─▶ Notification
```

| The pair's row | Reply | What changes |
|---|---|---|
| none | REQUEST_SENT | a PENDING row, my pending_sent + 1, friend_requested |
| PENDING, mine | REQUEST_SENT | nothing (a double click, two devices) |
| PENDING, theirs | FRIENDS | crossed: the accept steps (below), friend_accepted (D206 a) |
| FRIENDS | FRIENDS | nothing |
| DECLINED, mine, within 7 days | DECLINED_RECENTLY | nothing |
| DECLINED after 7 days, or I declined | REQUEST_SENT | the same row, my new request, friend_requested |

- One row per pair, keyed by (smaller id, larger id): A→B and B→A share it; `requester_id` says who asked (§5.14).
- The recipient must be an ACTIVE CUSTOMER in `user_copy` and not me, else NOT_FOUND (the same answer for every case).
- Limits: 500 friends (a sender at 500 is FRIEND_LIMIT at once), 50 waiting (the conditional UPDATE ... WHERE
  pending_sent < 50, so parallel sends never pass it: PENDING_LIMIT). A limit rolls the whole send back.
- The 7 days are the database's clock, read in the locking query (D207 a).
- The accept steps (`FriendAccept`, ENG-04 reuses them): both counters locked smaller id first, friends + 1 for both
  below 500 (else FRIEND_LIMIT, the request stays PENDING), the requester's pending_sent − 1, FRIENDS with
  friends_since, friend_accepted {from = requester, to = me, toUsername}.
- The reply: the recipient's card from `user_copy` (D208 a); a name it lacks is "". A bad id is FIELD_INVALID.
- Metric: `engagement_friend_requests_total{result=sent|repeat|crossed|limit|declined_recently}`.

## Subscriptions (ENG-07)

```
Subscribe {id}    channel = VENDOR in user_copy, ACTIVE|SUSPENDED (else NOT_FOUND)
                  INSERT subscriptions ON CONFLICT DO NOTHING ── 0 rows: a repeat, the state, nothing else
                  user_counters.subscriptions + 1 WHERE < 1,000 ── 0 rows: roll back, SUBSCRIPTION_LIMIT
                  channel_counters + 1, version + 1; count_dirty (CHANNEL, id)
Unsubscribe {id}  DELETE … RETURNING ── gone: both counters − 1 (never below 0), version + 1, count_dirty
```

- One transaction each, always locking the row, then my counters, then the channel's: no lock cycle. A deadlock
  would still be counted and answered SERVICE_UNAVAILABLE.
- Unsubscribe has no channel check, so a removed vendor's row can always go (D226 a).
- count_dirty keeps the first change's `since` (ON CONFLICT DO NOTHING, D229 a); ENG-11 sends and deletes it.
- GetSubscriptionStates (any logged-in role): at most 100 ids, each a UUID (else FIELD_INVALID ids); one state per
  id in its order, unknown channels false and 0; subscribedByMe only for a CUSTOMER (D227 a).
- Metric `engagement_subscriptions_total{action=subscribe|unsubscribe, result=changed|repeat|limit}`.
- ListMySubscriptions (CUSTOMER): channel ids and dates, newest first (created_at, channel id); the search by channel
  name (`user_copy.vendor_name`); DELETED channels left out, a channel the copy lacks listed by id (D228 a).
  GraphQL adds the cards, counts and videos. Its search and paging are `ListPaging`'s, shared with the Friends page:
  trimmed, one space between words, 1–50 characters, wildcards escaped, first 0 → 20, above 50 FIELD_INVALID, a
  signed cursor per list and filter.

## Likes (ENG-09)

```
Like {id}    video_copy row FOR SHARE: AVAILABLE? (else VIDEO_UNAVAILABLE, nothing written)
             INSERT likes ON CONFLICT DO UPDATE … WHERE unliked_at IS NOT NULL
               unliked ≤ undo-sec (10) ago: liked_at kept (Undo: same place in Liked)   else liked_at = now()
               already liked: 0 rows, a repeat
             video_counters + 1, version + 1; count_dirty (VIDEO, id)
Unlike {id}  UPDATE likes SET unliked_at = now() … WHERE unliked_at IS NULL: counter − 1 (never below 0), count_dirty
```

- The copy row's FOR SHARE is what keeps a like from outliving its video: marking the copy DELETED needs a row lock,
  so it waits for a like in flight (and ENG-13's clean-up in that transaction removes it), and a like after it reads
  DELETED (NFR-DI-08).
- The Undo window is the database's clock (D234 a); `RETURNING liked_at = now()` tells a fresh like from an Undo
  (D235 a). Unlike works for any id and never says VIDEO_UNAVAILABLE.
- GetLikeStates (any logged-in role): the rules of GetSubscriptionStates (D238 a). Who liked what is never returned.
- Metric `engagement_likes_total{action=like|unlike, result=changed|repeat|undo|unavailable}`.
- The job `engagement.purge-unliked` (one pod, PLT-07): at minute `0/N` of every hour, N =
  `engagement.likes.unliked-purge-interval-min` (60; it must divide 60), it deletes likes unliked more than
  `undo-sec` ago, in batches of `shared.purge.batch-size` on `likes_unliked_idx`, by the platform's PurgeRunner.

## Liked videos (ENG-10)

```
ListLiked {search, page}   CUSTOMER only, my likes only
  likes l (me, unliked_at IS NULL)  ⋈  video_copy v (AVAILABLE)             likes_user_liked_idx
  [lower(v.title) LIKE %t% OR lower(v.channel_name) LIKE %t%]               video_copy's trigram indexes
  (liked_at, video_id) < cursor  ORDER BY liked_at DESC, video_id DESC  LIMIT first + 1
  ──▶ [{videoId, likedAt}], pageInfo       GraphQL adds the cards (Video's GetVideoCards)
```

- A deleted video never shows; a suspended vendor's stays (still AVAILABLE); likes never expire. An Undo keeps its
  place, a fresh like goes to the top (ENG-09).
- The lists' rules (`ListPaging`): the search trimmed, 1–50, wildcards as themselves, never logged; first 0 is
  `engagement.liked.page-size` (12), more than `engagement.list.max-page-size` (50) is FIELD_INVALID first; the
  cursor is made for this list and its search (D239–D241 a).

## Sharing a video (ENG-12)

```
ShareVideo {idempotencyKey, videoId, friendIds}      CUSTOMER only
  friendIds: 1–20 UUIDs, none twice, not me                 else FIELD_INVALID friendIds (before any read)
  one transaction:
    rows for (me, key)? → that count, nothing else          a retry gets the first answer (D242 a)
    video_copy FOR SHARE: AVAILABLE?                        else VIDEO_UNAVAILABLE
    my FRIENDS pairs with them, FOR SHARE (id order)        any missing: NOT_FRIENDS, nothing shared (D243 a)
    INSERT shares … ON CONFLICT (from_user, client_request_id, to_user) DO NOTHING RETURNING
    one engagement.video_shared per new row (the row its aggregate, version 1; D244 a)
  ──▶ sharedWithCount = the click's rows
```

- The key decides: a reused key returns the first click's count whatever the rest asks. Two same clicks at once: the
  second waits on `shares_request_uk` and inserts nothing. A new click to the same friends is a new notice.
- The pairs' FOR SHARE makes a removal in flight hold the share back, which then sees it: a notice never reaches
  someone who was not a friend when it was sent. A suspended friend is still one (CR-07).
- Metric `engagement_shares_total{result=shared|repeat|not_friends|unavailable}`.
- Kept 90 days (ENG-14, `shares_created_idx`) and deleted with the video (ENG-13, `shares_video_idx`): later specs.

## Subscription lookups for Video and Notification (ENG-08)

```
Video        ── GetSubscribedChannels {user_id} ──▶ my channel ids, newest first, ≤ 1,000, no DELETED channel
Notification ── ListSubscribers {channel_id, after, page_size} ──▶ user ids in user_id order + next_cursor
```

- ListSubscribers pages by `user_id > after` on `subscriptions_channel_idx`: a resumed fan-out never doubles anyone
  (someone who subscribes meanwhile with a smaller id misses that notice, accepted). page_size 0 is 500
  (`engagement.subscribers.max-page-size`), below 0 or above it FIELD_INVALID; suspended customers are included.
- A channel user_copy lacks stays in GetSubscribedChannels, as in My subscriptions (D231 a).
- Each read is on the primary, read-only, `statement_timeout` 500 ms: slower is UNAVAILABLE (D233 a). A call for a
  user (x-user-id) is PERMISSION_DENIED.
- Only the right caller, in the mesh (D230 a): each method has its own GRPCRoute, AreFriends for chat,
  GetSubscribedChannels for video, ListSubscribers for notification; the rest of Engagement for graphql only.

## The friend check for Chat (ENG-06)

```
Chat ── FriendService/AreFriends {user_a, user_b} ──▶ lo, hi = sorted (PostgreSQL's uuid order)
        (1 s, 2 attempts, FAIL CLOSED)                SELECT EXISTS (… friend_pairs WHERE user_lo, user_hi, FRIENDS)
                                                 ◀── {friends}
```

- true only for a FRIENDS row; PENDING, DECLINED, no row, the same id twice and unknown ids are false. Read from the
  primary each time, in a read-only transaction with `statement_timeout` 500 ms (D225 a): slower is UNAVAILABLE.
- Only chat: the mesh's GRPCRoute for this one method lists chat alone, and Engagement's other methods don't list chat
  (`deploy/platform/allowed-calls.yaml`, D223 a). A call for a user (x-user-id) is PERMISSION_DENIED (D224 a).

## The Friends page (ENG-05)

```
ListFriends {search, page}           FRIENDS pairs, both sides (UNION ALL of the lo and hi indexes) ⋈ user_copy
                                     friends_since DESC, id; search on username or full name (1–50, empty = none)
ListFriendRequests {direction, page} PENDING pairs, RECEIVED (they asked) or SENT (I asked); requested_at DESC, id
RemoveFriend {id}                    FRIENDS row deleted, both friends − 1 (smaller id first); no event → NONE
```

- Paging: first 0 is 20, more than 50 FIELD_INVALID first (D218 a); a signed cursor of (time, pair id) made for the
  list and its filter: edited, or another search's or direction's, INVALID_CURSOR.
- The search: trimmed, one space between words, code points, wildcards escaped, capitals ignored (D220 a). At most
  500 friends, so no index of its own. Never logged.
- Someone user_copy lacks is listed with the id only and never matches a search (D221 a); a suspended friend or
  requester stays (CR-07). direction unset is FIELD_INVALID (D222 a).
- Remove: not friends NONE without error (safe to repeat, from either side); someone user_copy lacks NOT_FOUND. The
  other person isn't told; groups are untouched (Chat checks AreFriends only on new invites, FR-GR-13).
- The cursor key: the Secret `engagement-cursor-key` (`sparta/engagement/cursor-key` on AWS), mounted as the file
  `sparta.cursor.current-key` in `/var/run/secrets/sparta/cursor-key/`, which `application.yml` imports (D219 a).

## Answering a request (ENG-04)

| Action | The pair's row | Reply | What changes |
|---|---|---|---|
| Accept | PENDING, theirs | FRIENDS | the accept steps, friend_accepted |
| | FRIENDS | FRIENDS | nothing (a second click or device) |
| Decline | PENDING, theirs | NONE | DECLINED with declined_at, their pending_sent − 1, friend_request_declined |
| | DECLINED by me | NONE | nothing |
| Cancel | PENDING, mine | NONE | the row deleted, my pending_sent − 1, friend_request_cancelled |
| any | anything else | ALREADY_HANDLED | nothing ("Already handled" in the notice, FR-NT-05) |

- The row is locked FOR UPDATE, so of an accept, a cancel and a second device at once the first wins.
- friend_request_declined only finishes my notice (Notification): the sender is never told (CR-23).
- friend_request_cancelled is at the row's version + 1, a change after the request (D216 a).
- The requester's status is never looked at: a suspended customer's request can be accepted (CR-07). The reply's
  card is the other person's at any status, the id only when the copy has no row (D214 a).
- Counters are made and locked smaller id first, in PostgreSQL's uuid order (unsigned): a triangle of accepts
  (A–B, B–C, C–A) that makes new rows cannot wait in a circle.
- Metrics: `engagement_friend_answers_total{action=accept|decline|cancel, result=ok|already_handled|limit}`;
  `engagement_db_deadlocks_total` (expected 0): a deadlock in the friends' calls is counted and answered
  SERVICE_UNAVAILABLE (D215 a).

## How to run it locally

```bash
# PostgreSQL first (docker compose comes with PLT-02), then, from the repository root:
SPRING_DATASOURCE_PASSWORD=<local password> ./gradlew :services:engagement:bootRun
curl localhost:8081/actuator/health/readiness
```

Tests: `./gradlew :services:engagement:check` (needs Docker for Testcontainers): tests, coverage ≥ 70 %, the migration
upgrade test and locked versions (see `libs/platform-starter/README.md`, Build gates).

Image: `docker build -f deploy/docker/Dockerfile.service --build-arg SERVICE=engagement --build-arg GIT_COMMIT=$(git rev-parse HEAD) -t sparta/engagement:$(git rev-parse HEAD) .`

On kind:
`helm dependency build services/engagement/chart && helm upgrade --install engagement services/engagement/chart --set image.digest=<digest> --set-string secretValues.SPRING_DATASOURCE_PASSWORD=... --set-string secretValues.MIGRATION_DB_USERNAME=... --set-string secretValues.MIGRATION_DB_PASSWORD=...`

## Settings it reads

Every service reads the shared `sparta.service.*` settings (ports, timeouts, pool size) from
`contracts/config/config-catalogue.yaml`. Its own settings live under `sparta.engagement.*` in the
same catalogue and are read with `@ConfigurationProperties("sparta.engagement")`.

| Setting | Environment variable | Default | Used for |
|---------|----------------------|---------|----------|
| `shared.copy.resync-weekly-cron` | `SPARTA_COPY_RESYNC_WEEKLY_CRON` | catalogue | the copies' weekly resync (PLT-06) |
| `engagement.subscriptions.max` | `SPARTA_ENGAGEMENT_SUBSCRIPTIONS_MAX` | 1000 | the most channels one customer follows (ENG-07) |
| `engagement.subscribers.max-page-size` | `SPARTA_ENGAGEMENT_SUBSCRIBERS_MAX_PAGE_SIZE` | 500 | the default and largest ListSubscribers page (ENG-08) |
| `engagement.likes.undo-sec` | `SPARTA_ENGAGEMENT_LIKES_UNDO_SEC` | 10 | a like this soon after the unlike is an Undo (ENG-09) |
| `engagement.likes.unliked-purge-interval-min` | `SPARTA_ENGAGEMENT_LIKES_UNLIKED_PURGE_INTERVAL_MIN` | 60 | minutes between purges of unliked rows; divides 60 (ENG-09) |
| `engagement.liked.page-size` | `SPARTA_ENGAGEMENT_LIKED_PAGE_SIZE` | 12 | the Liked list's page when none is asked (ENG-10) |
| `engagement.share.max-friends` | `SPARTA_ENGAGEMENT_SHARE_MAX_FRIENDS` | 20 | the most friends one share names (ENG-12) |
| `engagement.list.page-size` | `SPARTA_ENGAGEMENT_LIST_PAGE_SIZE` | 20 | a list's page when none is asked (ENG-05) |
| `engagement.list.max-page-size` | `SPARTA_ENGAGEMENT_LIST_MAX_PAGE_SIZE` | 50 | the most a page may ask for (ENG-05) |
| `engagement.find-people.min-chars` | `SPARTA_ENGAGEMENT_FIND_PEOPLE_MIN_CHARS` | 3 | the shortest search text (ENG-02) |
| `engagement.find-people.max-chars` | `SPARTA_ENGAGEMENT_FIND_PEOPLE_MAX_CHARS` | 50 | the longest search text (ENG-02) |
| `engagement.find-people.max-results` | `SPARTA_ENGAGEMENT_FIND_PEOPLE_MAX_RESULTS` | 20 | the people one search gives (ENG-02) |
| `engagement.friends.max` | `SPARTA_ENGAGEMENT_FRIENDS_MAX` | 500 | the most friends one customer has (ENG-03) |
| `engagement.friends.pending-sent-max` | `SPARTA_ENGAGEMENT_FRIENDS_PENDING_SENT_MAX` | 50 | the most requests waiting (ENG-03) |
| `engagement.friends.declined-wait-days` | `SPARTA_ENGAGEMENT_FRIENDS_DECLINED_WAIT_DAYS` | 7 | the wait after a decline (ENG-03) |

Secrets (environment variables from the Kubernetes Secret, never in files): `SPRING_DATASOURCE_PASSWORD`. The
cursor key `sparta.cursor.current-key` comes as a mounted file (ENG-05).

## Contracts it serves and calls

- Serves: `grpc.health.v1` Health/Check; `EngagementService/FindPeople` (ENG-02), `SendFriendRequest` (ENG-03), `AcceptFriendRequest`, `DeclineFriendRequest`,
  `CancelFriendRequest` (ENG-04),
  `ListFriends`, `ListFriendRequests`, `RemoveFriend` (ENG-05); `FriendService/AreFriends` for chat (ENG-06);
  `Subscribe`, `Unsubscribe`, `GetSubscriptionStates`, `ListMySubscriptions` (ENG-07);
  `SubscriptionLookupService/GetSubscribedChannels` for video, `ListSubscribers` for notification (ENG-08);
  `Like`, `Unlike`, `GetLikeStates` (ENG-09); `ListLiked` (ENG-10); `ShareVideo` (ENG-12).
- Sends: engagement.friend_requested, friend_accepted (ENG-03), friend_request_declined, friend_request_cancelled
  (ENG-04), video_shared (ENG-12), all through the outbox.
- Consumes: account.created, renamed, suspended, reactivated, removed; video.published, updated, deleted (ENG-01).
- Calls: `AccountSyncService/ListAccountsForSync` and `VideoSyncService/ListVideosForSync` (the resyncs, ENG-01).

## Owner

Engagement (ENG specs).
