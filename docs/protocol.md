# Companion API protocol

This is the network boundary between the GPL Android app and AGPL companion
server. See [ADR-0003](adr/0003-messaging-companion-api.md),
[ADR-0004](adr/0004-licensing-gpl-agpl.md) and the
[Spring migration decision](adr/0007-managed-spring-admin.md).
The authoritative implementation is under `server/api/src/main/kotlin/`.

## Transport and authentication

Android uses an HTTPS base URL (HTTP is accepted only by explicit debug
installations). All Android routes below require a user API token in the
`Authorization` header with the `Bearer` scheme. Never send credentials in
query strings. API tokens are generated at provisioning time, shown once,
stored as SHA-256 hashes on the server and encrypted on the phone.

The server derives identity and message authorship from the authenticated
principal. Client-provided sender identity is ignored. Revoked/unknown user
tokens return `401`; admin session cookies cannot authenticate Android routes.

Administration uses a separate Spring Security session login, not user bearer
tokens. The old `API_ADMIN_TOKEN` is removed.

## Conventions

JSON bodies retain the Android v1 shapes. Unknown DTO fields are ignored.
Timestamps are epoch milliseconds. Errors are `{"error":"<reason>"}`:
`400` validation, `401` unauthorized, `403` forbidden (e.g. media outside the
caller's conversation), `404` missing user or record, `409` conflict,
`413` invalid message or media size, `503` PBX operation not confirmed.

## Health

`GET /health` is unauthenticated liveness:

```json
{"status":"ok"}
```

Liveness does not imply that PBX reconciliation or phone reachability works;
inspect the admin dashboard for PBX readiness.

`GET /ready` is unauthenticated readiness and probes PostgreSQL:

```json
{"status":"ok","database":"up"}
```

When the database is unreachable it answers `503` with `"database":"down"`.
Gate deployments and the Compose `api` healthcheck on `/ready`, never on
`/health` alone, now that PostgreSQL holds the state. `GET /actuator/health`
exposes the same probe (plus `info`); those are the only published Actuator
endpoints.

## User API (`/v1`)

### `GET /v1/me`

```json
{"username":"alice","displayName":"Alice"}
```

### `GET /v1/contacts`

All other API-active identities with derived presence:

- `"online"`: the user has an open realtime stream or a registered SIP
  contact on Asterisk.
- `"offline"`: neither, as confirmed by the PBX.
- `"unknown"`: no realtime stream and the PBX could not be queried.

`presenceUpdatedAtEpochMs` is when that state was observed (null when
unknown). PBX state is cached for about five seconds. An offline contact
also carries `lastSeenEpochMs`: the epoch millisecond at which their last
realtime session disconnected (or the account was disabled), truncated to
the minute. It is null (omitted) when the contact is online or has never
connected — last seen means "was last reachable", never "last clicked",
and it is derived from connection state only, never app activity.

```json
{
  "contacts": [{
    "username":"bob",
    "displayName":"Bob",
    "presence":"online",
    "presenceUpdatedAtEpochMs":1760000000000,
    "lastSeenEpochMs":1759901200000,
    "pinned":false,
    "muted":false,
    "archived":false
  }]
}
```

Each row also carries the caller's own conversation state for that peer
(Phase 18): `pinned`, `muted`, `archived` — false when the pair has no
stored state, so a fresh account needs no extra round trip.

### Conversation state: `GET`/`PUT /v1/conversations/{peer}/state`

Per-user pin/mute/archive (Phase 18), stored server-side so all devices of
an account agree. GET returns the state (absent state reads as all-false);
PUT updates any subset — `null` leaves a flag unchanged — and returns the
full state after the change.

- `pinned` sorts the conversation into the pinned top group of the chat
  list; at most 5 conversations can be pinned per user, a sixth pin is a
  `400`.
- `muted` suppresses notification fan-out to the user's devices (the app
  skips the shade for muted peers); unread badges are unaffected.
- `archived` hides the conversation behind the "Archived" list section. A
  new incoming message un-archives it for the recipient (WhatsApp
  behaviour) — applied server-side on the send path, and the app mirrors
  it locally so an offline device converges too.
- `404` unknown peer, `400` managing yourself; both endpoints derive the
  user from the authenticated principal, never from a body field.

```json
PUT /v1/conversations/bob/state
{"pinned":true}

200 {"pinned":true,"muted":false,"archived":false}
```

## Groups (`/v1/groups`)

Group chats (Phase 19, [ADR-0012](adr/0012-group-chat-scope.md)) extend the
pairwise model: membership lives in its own tables (`groups`,
`group_members`), never overloaded onto `recipient`. A group has exactly one
ADMIN — the creator; every other member is a MEMBER. Groups cap at 32
members; names are 1–64 characters after trimming.

- **Authorisation is membership.** Every group endpoint first resolves the
  caller's membership; a non-member gets `404` ("no such group"), never
  `403`, so a non-member cannot even learn that a group exists.
- **Authorship stays derived** (ADR-0003): no group request takes a sender
  field; the author is the authenticated principal.

### Group management

| Route | Body | Effect |
| --- | --- | --- |
| `POST /v1/groups` | `{"name":"Hike planning","members":["bob","carol"]}` | Creates the group; the creator joins as ADMIN, listed members as MEMBER (active users only, `404` unknown user, `400` blank/too-long name or too many members). Returns `201` with the group incl. members. |
| `GET /v1/groups` | none | Lists the caller's groups (with members), newest activity first. |
| `GET /v1/groups/{groupId}` | none | One group with its member list. `404` for non-members. |
| `PUT /v1/groups/{groupId}` | `{"name":"New name"}` | Renames; ADMIN only (`403` otherwise). |
| `POST /v1/groups/{groupId}/members` | `{"username":"dave"}` | Adds a MEMBER; ADMIN only. Unknown/inactive user `404`, over cap `400`; adding an existing member is an idempotent no-op. |
| `DELETE /v1/groups/{groupId}/members/{username}` | none | ADMIN removes anyone but themselves; a MEMBER may only remove themselves (= leave). Otherwise `403`. Leaving as the ADMIN is impossible by design — the admin disbands instead. |
| `DELETE /v1/groups/{groupId}` | none | Disbands; ADMIN only. Membership and messages cascade away server-side. |

```json
{
  "id":"grp-uuid",
  "name":"Hike planning",
  "creator":"alice",
  "createdAt":1760000000000,
  "updatedAt":1760000000000,
  "members":[
    {"username":"alice","role":"ADMIN","joinedAt":1760000000000},
    {"username":"bob","role":"MEMBER","joinedAt":1760000001000}
  ]
}
```

### `POST /v1/groups/{groupId}/messages`

Sends one group message — text (Phase 19) or image/voice (Phase 21);
authorship comes from the principal, visibility from membership.

```json
{"content":"trailhead at nine","clientKey":"random-per-logical-message"}
{"content":"","clientKey":"...","type":"IMAGE","mediaId":"<upload id>"}
{"content":"","clientKey":"...","type":"VOICE","mediaId":"<upload id>","durationMs":4200,"waveform":"10,80,40"}
```

- Text: `content` must be nonempty and at most 8192 UTF-8 bytes (`413`), the
  same cap as pairwise text.
- `replyToId` optionally quotes a message that must belong to the same group
  (`400` otherwise).
- IMAGE/VOICE (Phase 21): `mediaId` must reference media the caller uploaded
  to `POST /v1/media` **scoped to this group** (`groupId`, not `peer`) —
  unknown media `404`, pairwise media / another group's media / another
  member's upload `403`, not `ready` `400`, missing `mediaId` `400`. VOICE
  additionally requires audio media (`400` otherwise), `durationMs` in
  1–600 000 (`400`) and a numeric `waveform` (`400`), normalized exactly like
  the pairwise voice path.
- Idempotency is per `(sender, groupId, clientKey)` — its own partial unique
  index, never the pairwise triple. Retrying returns the original record.
- The stored row keeps `recipient` empty and carries `group_id`; the
  fan-out reaches every member over the websocket (`group-message`, which
  carries `type`/`mediaId`/`width`/`height`/`durationMs`/`waveform` like the
  pairwise `new-message`).

Response `201` is the pairwise message record with two group additions:
`groupId` names the conversation and `readCount` (int) says how many members
have read the message so far — null/absent on pairwise messages.

### `GET /v1/groups/{groupId}/messages`

Paginated history for the group; identical cursor semantics to pairwise
history (`MessagesPageDto` shape, URL-safe Base64 of
`"<createdAtEpochMs>:<messageId>"`, `limit` default 50). Each message carries
its reactions, and `readCount` instead of a single `readAt`.

### `POST /v1/groups/{groupId}/read`

Marks the group's messages read for the calling member. The reader is the
authenticated principal; the caller's own messages are never marked.

```json
{"upToMessageId":"uuid"}
```

`upToMessageId` is optional and means "that message and every earlier one",
like the pairwise mark. A foreign or unknown id is a `400`. Read state is
stored per `(message, reader)` in `group_message_reads` — one row per member,
idempotent, first mark wins the timestamp.

Response `200` is the pairwise mark shape
(`{"messageIds":[...],"readAt":...}`). Every member's devices receive a
`group-message-read` frame naming the `reader`, so each device converges the
"N read" counter idempotently (ADR-0010 extended to N readers). Only the
foreground group chat marks read — never a notification handler or background
sync.

### Group reactions and deletion

- `PUT`/`DELETE /v1/groups/{groupId}/messages/{messageId}/reactions` —
  add/replace/remove the caller's reaction, one per author per message,
  exactly the pairwise ADR-0011 rules. The message must belong to
  `{groupId}` and the caller must be a current member; anything else is
  `404`. Members receive a `group-reaction` frame.
- `DELETE /v1/groups/{groupId}/messages/{messageId}` — tombstone for all
  members. The author or the ADMIN may delete (`403` otherwise); the
  tombstone fans out as `group-deleted`. Idempotent like the pairwise
  delete.
- The pairwise endpoints (`/v1/conversations/{peer}/...`) reject group
  messages with `404` — a group row is never reachable through a peer path.

### Group calls (`/v1/groups/{groupId}/calls`)

One active call per group — the **bridge is the call** (Phase 20,
[ADR-0014](adr/0014-group-calls-confbridge.md)). The API opens a confbridge
bridge over AMI (`conf-<uuid>`, generated server-side, never client-supplied)
and destroys it when the last participant leaves. Membership is the only
authorisation; non-members get `404` on every path, like all group endpoints.
Any member may start a call.

| Route | Body | Effect |
| --- | --- | --- |
| `POST /v1/groups/{groupId}/calls` | `{"withVideo":false}` (optional) | Starts a call: opens the bridge, records it, fans `group-call-invite` to every member except the starter. `201` with the call; a call already running returns `200` with the same bridge (idempotent). PBX failure is an explicit `503`. |
| `GET /v1/groups/{groupId}/calls/active` | none | The group's active call, or literal `null` when none is running. |
| `POST /v1/groups/{groupId}/calls/{bridgeId}/join` | none | Records a member joining the bridge their device just dialled; fans `group-call-state` (`joined`) to every group member. `404` for non-members or unknown bridge. |
| `POST /v1/groups/{groupId}/calls/{bridgeId}/leave` | none | Records a member leaving and fans `group-call-state` (`left`); the **last leave** destroys the bridge, ends the call and fans `ended` with `reason:"last-member-left"`. A failed destroy returns `503`, leaves the call pending, and is retried by reconciliation; clients are never told `ended` while media remains live. Idempotent re-leave is harmless. |

```json
{
  "bridgeId":"conf-c353a2e5-8d11-4074-9905-17a929446b34",
  "groupId":"grp-uuid",
  "starter":"bob",
  "withVideo":true,
  "startedAt":1760000000000
}
```

**Media path** (unchanged SIP flows): the app dials `sip:conf-<bridgeId>@…`
through its normal registration. Before the static `Confbridge(${EXTEN})`
entry, Asterisk calls the private `/internal/pbx/conference-access` endpoint
using the existing PBX credential. Only an active current group member is
admitted; non-members, removed members, disabled users and lookup failures
are rejected. Busy members
are handled client-side: a device already in a call auto-declines (the
existing one-call policy, ADR-0006), which reads to the caller as
"unavailable". Video inside the bridge is VP8 relayed like pairwise calls.

### `POST /v1/conversations/{peer}/messages`

```json
{"recipient":"bob","content":"hello","clientKey":"random-per-logical-message"}
```

- `recipient` must match `{peer}` (`400`).
- Text messages: `content` must be nonempty and at most 8192 UTF-8 bytes
  (`413`); `type` defaults to `TEXT`.
- The peer must exist and be active (`404`); self-messaging returns `400`.
- Extra sender fields never change authorship.
- Idempotency is per `(sender, recipient, clientKey)`. Retrying the same
  logical message returns its original record, not a duplicate.

Response `201`:

```json
{
  "id":"uuid",
  "sender":"alice",
  "recipient":"bob",
  "content":"hello",
  "createdAt":1760000000000,
  "clientKey":"random-per-logical-message",
  "type":"TEXT"
}
```

`readAt` is the epoch millisecond at which the recipient read the message. It
is omitted while the message is unread, so a message the caller just sent
never carries it.

#### Reply to a message

Send `{"type":"TEXT","recipient":"bob","content":"...","replyToId":"<id>",
"clientKey":"..."}` to quote an existing message (ADR-0011, Phase 9). The
`replyToId` is nullable and optional; when present it must reference a
message that belongs to the caller's conversation with `{peer}` — a
self-reference, a cross-conversation reference or an unknown id is `400`. The
quoted snapshot is rendered by the client from the referenced message when it
is in the local cache and from nothing otherwise. `replyToId` appears in
history responses and in the `new-message` event payload; it is omitted (null)
for non-replies.

#### Delete a message

`DELETE /v1/conversations/{peer}/messages/{messageId}` tombstones a message
for both sides (ADR-0011, Phase 10). Either conversation participant may
delete; the deleter is derived from the authenticated principal, never from
the body. The server clears the message content and stamps `deletedAt` and
`deletedBy`; the row itself stays so pagination, ids and reply references
remain stable — sync can never resurrect the text.

- Response `200` is the tombstone shape: `content` is `""`,
  `deletedAt` is the deletion epoch millisecond, `deletedBy` is the deleter's
  username. `404` unknown message, `403` when the message is not in the
  caller's conversation with `{peer}`.
- The call is idempotent: deleting an already-deleted message returns the
  first tombstone unchanged.
- A `message-deleted` frame is pushed to both participants
  (see [Realtime events](#realtime-events-websocket)).
- *Delete for me* has no endpoint: it is a client-local hide with no server
  change, so the peer keeps the message and a history reload brings it back.
- A tombstoned message still satisfies reply references; the client renders
  the quote from its cached copy (ADR-0011).

#### Edit a message

`PUT /v1/conversations/{peer}/messages/{messageId}` re-stores the content of
one message (Phase 17). Only the author may edit (the server derives the
editor from the authenticated principal); there is no time window,
consistent with the deletion decision above.

- Body is `{"content":"new text"}`; the same 8 KiB content cap as sends
  applies, and a blank body is a `400`.
- `403` when the caller is not the author, `404` unknown message or a
  message outside the caller's conversation with `{peer}`, `409` when the
  message is tombstoned (deletes take precedence) or not a text message.
- Response `200` is the updated message record including `editedAt`.
- The read receipt is preserved: an edit never un-reads a message (ADR-0010
  — a receipt means a human looked at the message).
- A `message-edited` frame is pushed to both participants
  (see [Realtime events](#realtime-events-websocket)).
- Edited text bubbles show an "edited" hint next to the time; the bubble's
  content description announces it.

#### Image messages

Send `{"type":"IMAGE","recipient":"bob","mediaId":"<id>","clientKey":"..."}`.
The `content` field stays empty for image messages.

- `mediaId` must reference media uploaded to `POST /v1/media` by the caller
  for this peer (`404` unknown media, `403` when the record belongs to
  another conversation, `400` when it is not `ready`, missing `mediaId` is
  `400`).
- The server derives the author from the authenticated principal and stores
  `width`/`height` from the upload record — clients cannot fake dimensions.

Image fields in responses: `type` (`"TEXT"` default, or `"IMAGE"`),
`mediaId` (null for text), `width`/`height` (decoded pixel dimensions of the
original image; `0`/absent when unknown). The same fields appear in history
responses and in the `new-message` event payload.

#### Voice messages

Send `{"type":"VOICE","recipient":"bob","mediaId":"<id>","clientKey":"..."}`.
The `content` field stays empty for voice messages.

- `mediaId` must reference audio media uploaded to `POST /v1/media` by the
  caller for this peer (`404` unknown media, `403` when the record belongs to
  another conversation, `400` when it is not `ready`).
- `durationMs` (integer milliseconds, 1–600 000) and `waveform` (comma-separated
  integer amplitudes `0`–`100`, at most 64 samples, up to 255 characters) are
  required body fields; the server clamps each amplitude to `0`–`100`, caps the
  sample count at 64 and stores the result.
- The server derives the author from the authenticated principal and stores
  the duration and waveform; clients cannot fake either.
- Audio media is capped at 50 MB server-side.

Voice fields in responses: `type` (`"TEXT"` default, `"IMAGE"` or `"VOICE"`),
`mediaId` (null for text), `durationMs` (integer milliseconds, absent when
unknown), `waveform` (comma-separated integer amplitudes `0`–`100`, at most 64
samples, absent for text/image). The same
fields appear in history responses and in the `new-message` event payload.

The cursor is URL-safe Base64 of `"<createdAtEpochMs>:<messageId>"`.
Pagination uses both timestamp and message ID so records sharing a timestamp
are not skipped. `nextCursor` is null for an empty page; otherwise it identifies
the last record. Clients deduplicate by message ID.

### `GET /v1/conversations/{peer}/search?q=` — retired (Phase 22, ADR-0015)

The Phase 16 server-side full-text search endpoint is retired: with E2EE the
server stores only ciphertext (`content = ''` on encrypted rows), so this
route no longer exists and answers `404` (proven by `ApiIntegrationTest`).
The V11 `search_text` column stays per the forward-only migration rule but is
no longer queried. In-chat search is client-side over each device's cached,
decrypted history (see the E2EE section below).

### `GET /v1/conversations/{peer}/messages`

Returns conversation history in both directions, newest first.
`limit` defaults to 50 and is clamped to 1-200. Optional `cursor` is the
previous response's opaque `nextCursor`; invalid cursors return `400`.

```json
{
  "messages": [{
    "id":"uuid",
    "sender":"alice",
    "recipient":"bob",
    "content":"hello",
    "createdAt":1760000000000,
    "clientKey":"random-per-logical-message",
    "readAt":1760000005000
  }],
  "nextCursor":"MTc2MDAwMDAwMDAwMDp1dWlk"
}
```

The cursor is URL-safe Base64 of `"<createdAtEpochMs>:<messageId>"`.
Pagination uses both timestamp and message ID so records sharing a timestamp
are not skipped. `nextCursor` is null for an empty page; otherwise it identifies
the last record. Clients deduplicate by message ID.

`readAt` is omitted while the message is unread and is otherwise the epoch
millisecond at which the recipient read it. It is set for both directions of
the conversation: a message you received carries the moment you read it, a
message you sent carries the moment the peer read it.

### `POST /v1/conversations/{peer}/read`

Marks the messages `{peer}` sent to the caller as read.

```json
{"upToMessageId":"uuid"}
```

- `upToMessageId` is optional. Without it the whole conversation is marked;
  with it the mark covers that message and every earlier one in the
  conversation.
- The peer must exist (`404`); marking your own messages returns `400`.
- A message that is not part of the caller's conversation with `{peer}` is
  `404`, whether it names another user's message or the caller's own.
- The body carries no identity: the reader is the authenticated principal and
  the author is `{peer}`.
- Marking is idempotent. A message that is already read keeps its original
  timestamp; only unread messages change.

Response `200`:

```json
{"messageIds":["uuid"],"readAt":1760000005000}
```

`messageIds` lists the messages this call actually changed, in conversation
order. An empty list means nothing changed. `readAt` is the time of the mark.

Clients call this only while the conversation is on screen. A notification, a
background sync or a cursor catch-up must not mark anything read — a receipt
means a human looked at the message.

### `PUT /v1/conversations/{peer}/messages/{messageId}/reactions`

Adds or replaces the caller's reaction on a message (Phase 8, ADR-0011).
One reaction per author per message: reacting again replaces the emoji.

```json
{"emoji":"👍"}
```

- Any emoji codepoint is accepted (no curated set); the server stores the
  string as received.
- The message must belong to the caller's conversation with `{peer}`
  (`404` otherwise); a non-participant cannot react.
- Reacting when a reaction exists is an upsert: the row is replaced, never
  duplicated.

Response `200` — the full reaction list for the message after the change:

```json
[{"authorUsername":"bob","emoji":"👍","createdAt":1760000006000}]
```

Both participants also receive a `message-reaction` event on the realtime
stream.

### `PUT /v1/conversations/{peer}/messages/{messageId}`
Re-stores the content of one message (Phase 17, ADR-0011 pattern: no time
window, deletes take precedence). Only the author may edit; editing a
tombstoned message or a non-text message is a `409`. The read receipt is
preserved (an edit never un-reads a message, ADR-0010). A `message-edited`
WS event fans to both participants so every device re-renders the bubble
without a history refresh.

```json
PUT /v1/conversations/bob/messages/<id>
{"content": "hello bob"}

200  {"id":"<id>","content":"hello bob","editedAt":1760000001000,…}
400  (blank/too-large content)
403  (not the author)
404  (no such message)
409  (tombstoned or non-text)
```

### `DELETE /v1/conversations/{peer}/messages/{messageId}/reactions`

Removes the caller's reaction. Idempotent: removing when no reaction exists
is a success with no effect.

Response `200`: the reaction list for the message after the change
(normally empty).

Reactions are never sent on behalf of someone else: the author is the
authenticated principal, never a body field.

### `POST /v1/conversations/{peer}/read`

## Media (`/v1/media`)

Media endpoints share the Android bearer authentication and are exempt from
CSRF. Uploads are `multipart/form-data` with the parts `file` (binary) and
`peer` (username). Tomcat accepts request bodies up to 54 MB with files up to
52 MB; the service caps images at 16 MB and audio at 50 MB. Store limits
follow [ADR-0009](adr/0009-media-storage-s3.md) (in-memory store by default,
S3-compatible object storage when enabled).

### `POST /v1/media`

Authenticated multipart upload scoped to exactly one conversation: the form
carries **exactly one of** `peer` (pairwise, Phase 6/11) or `groupId` (group,
Phase 21) — both or neither is `400`. The server records ownership (`owner` =
authenticated principal, plus `peer` or `groupId`), never client-supplied
identity. A group upload first checks membership like every group path: a
non-member gets `404` ("no such group").

- Content types are allow-listed: images (`image/jpeg`, `image/png`,
  `image/webp`, `image/gif`) and audio (`audio/mpeg`, `audio/ogg`,
  `audio/mp4`, `audio/aac`, `audio/wav`). Anything else is `400`.
- Images: `400` above 16 MB; audio: `400` above 50 MB; oversize multipart
  requests fail with the servlet's limit error before reaching the handler.
- For images the server decodes dimensions and generates a JPEG thumbnail
  (long edge capped at 256px, never enlarged) at upload time.

Response `201`:

```json
{
  "id":"uuid",
  "owner":"alice",
  "peer":"bob",
  "groupId":null,
  "contentType":"image/jpeg",
  "byteSize":123456,
  "sha256":"<hex>",
  "createdAt":1760000000000,
  "width":320,
  "height":200
}
```

`peer` is null for group media and `groupId` is null for pairwise media — a
media row belongs to exactly one conversation (V16 CHECK). `width`/`height`
are null for non-image content. Sending this `id` with
`POST /v1/conversations/{peer}/messages` (`type=IMAGE`) or
`POST /v1/groups/{groupId}/messages` attaches it to a message; only a
participant of the owning conversation may reference it.

### `GET /v1/media/{id}`

Streams the original bytes. Pairwise media: only the owner or the conversation
peer may fetch. Group media: the owner or **any group member** may fetch
(membership is the authorisation, exactly like the group REST paths). `403`
otherwise, `404` unknown id. Content type and length come from the
stored object; responses are `no-store` because bearer auth cannot use shared
caches.

### `GET /v1/media/{id}/thumbnail`

Streams the server-generated JPEG thumbnail for images (falls back to the
original for non-images). Same authorization as `GET /v1/media/{id}`.

## Calls (SIP media)

Calls never traverse the companion API. The app registers directly with the
managed Asterisk endpoint (SIP/UDP in development, SIP/TLS with mandatory
SRTP in release builds) and media is relayed by Asterisk
(`direct_media=no`); there is no ICE configuration on the PBX
([ADR-0013](adr/0013-video-calls.md)).

- **Audio** follows the admin codec preference order; managed endpoints
  publish `allow=<codecs>` (for example `allow=opus,ulaw`).
- **Video** is VP8 only. With `video = vp8` the endpoint publishes
  `allow=<codecs>,vp8`, and a video INVITE carries `m=video ... RTP/AVP 96`
  with `a=rtpmap:96 VP8/90000`. With `video = none` the offer is answered with
  `m=video 0` and the call continues as audio. Other video codecs (H264,
  VP9, AV1) are not negotiated.
- **Camera off** re-INVITEs `videoDirection=RecvOnly` (the peer stays
  visible); **leaving the call screen** re-INVITEs with video disabled
  entirely while audio keeps running.
- The RTP range is `10000-10100/UDP` for both streams of a video call (audio
  and video, each with RTCP). Nothing about pairwise calls is stored by the
  API; the server only provisions SIP identities and records call state for
  administration.
- **Group calls** (Phase 20, [ADR-0014](adr/0014-group-calls-confbridge.md))
  dial a confbridge bridge (`conf-<uuid>`) through the same registration;
  the bridge lifecycle, membership checks and fan-out frames are API-side
  (see the group calls section above). Pairwise flows are untouched.

## Realtime stream (`/v1/ws`)

Upgrade `GET /v1/ws` over WSS with the active user token in the
`Authorization` header using the `Bearer` scheme. Query tokens are rejected.
Invalid credentials close with `1008` immediately after upgrade.

- Multiple sessions per user receive events; a second connection does not
  disconnect the first. Events fan out to **all** of a user's sessions, so
  with several devices signed in, every device sees every event.
- Server text frames retain the Android envelope:
  `{"type":"new-message","payload":"<JSON string>"}`. Decode `payload` as
  a message record containing `id`, `sender`, `recipient`, `content`,
  `createdAt`, `clientKey`, `type`, `mediaId`, `width`, `height`,
  `replyToId`.
- Events go to sender and recipient. They accelerate updates but do not
  replace durable cursor synchronization after reconnection.
- `{"type":"presence","payload":"<JSON string>"}` goes to every other
  connected user when a user's derived presence changes: first/last stream
  opened or closed, or a SIP registration change seen by the periodic PBX
  check (about every 10 seconds). The payload is
  `{"username":"bob","presence":"online","updatedAt":1760000000000,
  "lastSeenAt":1759901200000}`. `lastSeenAt` is present only when the user
  is offline: the millisecond their final realtime session disconnected
  (minute-granular, null while online or never connected). Clients ignore
  event types they do not know.
- `{"type":"message-read","payload":"<JSON string>"}` goes to the author of the
  messages that were read **and to the reader's other sessions**, so every
  device of an account converges on the same read state (Phase 13). The
  payload is
  `{"messageIds":["uuid"],"readAt":1760000005000}` and lists the messages the
  reader has just read, in conversation order. The author shows them as read;
  a reader device that did not perform the mark applies it idempotently —
  clearing its unread badge and cancelling that conversation's notification.
  Applying a receipt twice is harmless.
- `{"type":"typing","payload":...}` is an ephemeral fan-out
  (Phase 7): the client sends `{"typing":true}` or `{"typing":false}` over
  the socket; the server relays it to the sender's conversation partners as
  `{"peer":"bob","typing":true}`. Nothing is persisted. A peer with no
  recent message in either direction is not reachable via this signal.
  The `payload` may be an embedded JSON **object** (what the app sends) or a
  JSON **string** — the server accepts both and normalizes (E2E 2026-11-08;
  earlier builds silently dropped the object form).
  The same client frame may carry a group variant
  (Phase 19): `{"type":"typing","payload":{"groupId":"grp-uuid",
  "typing":true}}` relays as `{"peer":"","typing":true,"groupId":"grp-uuid"}`
  to every group member except the composer. The single `"typing"` branch
  handles both: a payload with `groupId` routes by membership, without it
  routes pairwise. Nothing is persisted.
- `{"type":"group-message","payload":"<JSON string>"}` (Phase 19) fans a
  stored group message out to every member. The payload is the pairwise
  message record with `groupId` set and `recipient` empty; `readCount`
  (how many members have read it) appears on history rows and updates
  through the read frames below.
- `{"type":"group-message-read","payload":"<JSON string>"}` (Phase 19) is
  the per-member read fan-out:
  `{"groupId":"grp-uuid","reader":"bob","messageIds":["uuid"],
  "readAt":1760000005000}`. Every member receives it — including the
  reader's other sessions — so all devices converge the same "N read"
  counters; the `reader` field is what makes the convergence idempotent.
  Applying a frame twice is harmless.
- `{"type":"group-reaction","payload":"<JSON string>"}` (Phase 19) mirrors
  `message-reaction` for groups:
  `{"messageId":"uuid","groupId":"grp-uuid","authorUsername":"alice",
  "emoji":"👍","action":"added|removed"}`. Members apply it to the cached
  message immediately.
- `{"type":"group-deleted","payload":"<JSON string>"}` (Phase 19) mirrors
  `message-deleted` for groups:
  `{"messageId":"uuid","groupId":"grp-uuid","peer":"","deletedBy":"bob",
  "deletedAt":1760000000000}`. `peer` is empty for group events; `groupId`
  names the conversation. REST history remains authoritative after a
  reconnect, as with the pairwise tombstone.
- `{"type":"group-call-invite","payload":"<JSON string>"}` (Phase 20) rings
  every member except the starter:
  `{"groupId":"grp-uuid","bridgeId":"conf-<uuid>","starter":"bob",
  "withVideo":false}`. A device already in a call auto-declines silently
  (the one-call policy); everyone else rings. Nothing is persisted — the
  call state lives in the `group_calls` rows and the bridge.
- `{"type":"group-call-state","payload":"<JSON string>"}` (Phase 20) is the
  call's lifecycle fan-out to **every** group member:
  `{"groupId":"grp-uuid","bridgeId":"conf-<uuid>","state":"joined|left|ended",
  "by":"carol","members":["bob","carol"],"reason":null}`. `members` names
  the group for state targeting and who is on the bridge after the change;
  `reason` (`"last-member-left"`) is present only on `ended`. The first
  `joined` is what stops the ringing on every other device.
- `{"type":"message-reaction","payload":"<JSON string>"}` (Phase 8) is a
  durable fan-out of a reaction change. Both conversation participants
  receive it; the client applies the add or remove to the cached message so
  chips update immediately without a poll. The payload is
  `{"messageId":"uuid","peer":"bob","authorUsername":"alice","emoji":"👍","action":"added|removed"}`;
  `peer` is the other participant (not the author), so each device can tell
  its own reaction apart from the peer's.
- `{"type":"message-deleted","payload":"<JSON string>"}` (Phase 10) is a
  durable fan-out of a tombstone. Both conversation participants receive it;
  the client renders the placeholder immediately without a history refresh.
  The payload is
  `{"messageId":"uuid","peer":"alice","deletedBy":"bob","deletedAt":1760000000000}`;
  `peer` is the other participant (not the deleter), `deletedBy` names who
  deleted the message. Events accelerate but REST history remains
  authoritative: after a reconnect the tombstone also appears in history
  responses (`deletedAt`/`deletedBy` on the message).
- `{"type":"message-edited","payload":"<JSON string>"}` (Phase 17) is a
  durable fan-out of an edit. Both conversation participants receive it;
  the client re-renders the bubble with the new content and the "edited"
  hint immediately without a history refresh. The payload is
  `{"messageId":"uuid","peer":"bob","content":"hello","editedAt":1760000001000}`;
  `peer` is always the recipient (only the author edits), `editedAt` is the
  edit epoch millisecond. The read receipt is untouched, and events
  accelerate but REST history remains authoritative (`editedAt` also
  appears on the message in history responses).
- Client frames do not create messages. Use the HTTP send endpoint.
- Disable/reset closes all user streams with `1008`.

## Admin API (`/v1/admin`)

`/admin/` serves Thymeleaf account/PBX administration. Keep `/admin/**` and
`/v1/admin/**` on a private HTTPS router.

1. `GET /admin/login` establishes a session and renders `_csrf`.
2. `POST /admin/login` submits form fields `username`, `password`, `_csrf`.
   Credentials must match `ADMIN_USERNAME` and `ADMIN_PASSWORD`. Success
   redirects to `/admin/`; failure to `/admin/login?error`.
3. Keep the session cookie, read the new CSRF token from the authenticated
   page and send `X-CSRF-TOKEN` on every admin API POST.
4. `POST /admin/logout` invalidates the session (also requires CSRF).

Unauthenticated admin requests redirect to login. Missing/invalid CSRF tokens
return `403`. Responses are no-store; pages apply CSP and frame denial.

| Route | Body | Effect |
| --- | --- | --- |
| `POST /v1/admin/create-user` | `{"username":"bob","displayName":"Bob","sipPassword":"<optional passphrase>"}` | Creates and provisions API/PBX identity. `201` when ready, `202` when saved but PBX pending. Returns `username`, `displayName`, `apiToken`, `sipSecret`, `ready`. Save both secrets once even if pending. |
| `POST /v1/admin/reset-user` | `{"username":"bob","sipPassword":"<optional passphrase>"}` | Replaces both credentials and ends calls. Returns the same credential shape with readiness. Old API token stops working immediately. |
| `POST /v1/admin/revoke-user` | `{"username":"bob"}` | Blocks API/SIP, closes streams and ends calls. `503` means PBX change remains pending; API is already blocked. |
| `POST /v1/admin/set-enabled` | `{"username":"bob","enabled":true}` | Enables/disables and reconciles PBX. |
| `GET /v1/admin/list-users` | none | Lists `username`, `displayName`, desired `enabled`, confirmed `active`. No secrets. |
| `GET /v1/admin/pbx` | none | Desired settings, sync state, endpoints and active channels. Unreachable PBX returns `503`. |
| `POST /v1/admin/pbx/settings` | `{"codecs":"opus,ulaw","ringSeconds":30,"maxContacts":2,"externalAddress":"","localNetwork":"","symmetricMedia":true,"video":"vp8"}` | Validates, persists, applies and verifies settings. `video` is `vp8` or `none`. |
| `POST /v1/admin/pbx/reconcile` | `{}` | Retries configuration and pending disconnections. |

Usernames match `[a-z][a-z0-9-]{0,31}`, excluding dialplan special extensions
`s`, `h`, `i`, `t`. Duplicate names return `409`. SIP passphrases accept
24-1024 characters, including hyphens, without truncation; omitted/empty
values generate a random secret. API tokens always remain generated.

The same lifecycle is available through `stringtelephone-provision`, which
authenticates to the running server. See [operations](operations.md).

## End-to-end encryption (ADR-0015, Phase 22)

One-to-one `TEXT` messages are end-to-end encrypted with Signal's PQXDH +
Double Ratchet. The server is a ciphertext relay and never sees plaintext:

- `PUT /v1/keys` publishes the caller's key bundle (identity, signed prekey,
  Kyber last-resort prekey, one-time prekeys); `GET /v1/keys/me` returns the
  caller's own bundle; `GET /v1/keys/{peer}` returns a peer's bundle (null if
  never published); `GET /v1/keys/{peer}/one-time` atomically consumes one
  one-time prekey (404 when none remain). The `V17` migration creates the key
  directory tables and `message_envelopes`.
- An encrypted TEXT is stored with `content = ''` and one envelope per
  recipient (`"2:<base64>"` for an established session, `"3:<base64>"` for a
  fresh PQXDH session), each envelope `"<type>:<base64>"` capped at 16384 chars
  and validated against `^[23]:[A-Za-z0-9+/]+={0,2}$`. The sender also
  encrypts a self-copy so its own history decrypts. Groups fan one envelope out
  to every member including the author.
- WebSocket fan-out is personalized: each recipient device receives the frame
  carrying *its own* envelope (for edits, the author is derived from the
  cached message because the wire `peer` is always the recipient).
- A missing or failed session fails the send honestly instead of leaking
  plaintext; undecryptable envelopes render a placeholder. Identity changes
  surface a safety-number warning until acknowledged: until the user verifies
  the new key out of band, libsignal refuses new handshakes and decrypts for
  that peer, so sends fail honestly and incoming messages render the
  placeholder. Acknowledging the banner ("I verified it") accepts the peer's
  currently published identity key, so new sessions process again. The
  server-side search endpoint is retired (`404`); search is client-side over
  each device's cached, decrypted history.
- Calls stay PBX-relayed (liblinphone); reactions/replies/deletion stay
  plaintext metadata; media encryption is deferred to Phase 23.

## Not included

Remote message deletion (tombstones exist but are metadata-only), PSTN/trunk
management, or push delivery to a phone whose app process is not running. Local
app clearing does not delete server history. See [operations](operations.md)
for failure recovery.
