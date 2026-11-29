# Daemon API Contract

AgentsTerm communicates with `agentsterm-daemon` over HTTP and WebSocket inside the Tailscale WireGuard tunnel.

## Authentication

Bearer authentication is always enabled:

- REST endpoints require `Authorization: Bearer <token>`.
- The WebSocket endpoint (`/ws`) accepts `Authorization: Bearer <token>` or `?token=<token>`.

The app and the daemon always run matching versions (each APK pins the daemon release built from the same commit, and the daemon self-updates to it), so a payload change can update both sides together without supporting older builds. Typed Rust wire models live in `daemon-rs/src/protocol.rs`, and bidirectional Rust ↔ Kotlin contract fixtures live in `contracts/wire-v1/`.

## Endpoints

| Endpoint | Purpose |
| :--- | :--- |
| `GET /api/info` | Returns server `version`, `protocolVersion`, git `commit`, `buildHash`, `runtime` (`"rust"`), `hostname`, `tailscaleIp`, `defaultCwd`, `defaultSystemPrompt`, `defaultSystemPromptFullAccess`, `attachments` (image upload limits), `artifacts` (HTML artifact limits and `gistPublishAvailable`), `skills` (`maxPerMessage`, `maxInstructionBytes`), `pty` (interactive PTY capabilities), `selfUpdate` (`supported`, `rollbackAvailable`, `previousBuildHash`, `lastError`), and detected `agents[]` (including discovered `models[]` and `defaultModel`). |
| `GET /api/daemon/update` | Returns the current in-place self-update status (`state`, `targetVersion`, `targetBuildHash`, `currentBuildHash`, `activeTabIds`, `activeTurnsCount`, `whenBusy`, `detail`, `error`, `rollbackAvailable`, `previousBuildHash`, `lastError`, `updatedAt`). |
| `POST /api/daemon/update` | Starts a verified in-place daemon self-update (`version`: `"latest"` or validated release tag, optional `expectedHash`, optional `whenBusy`: `"defer"` \| `"reject"` \| `"force"`, optional `force`). Custom URLs are never accepted via HTTP. Returns `202 Accepted` (or `200 OK` if already `up_to_date`, `409 Conflict` if busy/disabled/in-progress). Calling with `whenBusy: "force"` while `pending_restart` promotes the staged binary immediately. |
| `DELETE /api/daemon/update` | Cancels an in-progress download or deferred `pending_restart` update and removes any staged binary (returns `409` if restart is already underway). |
| `POST /api/daemon/rollback` | Restores the previous known-good `~/.agents-term/bin/agentsterm-daemon.prev` backup and restarts in-place (`whenBusy`: `"force"` (default) \| `"defer"` \| `"reject"`). Returns `409 Conflict` (`no_rollback_available`) when no previous backup is available. |
| `GET /api/agents/:agent/models` | Returns (and optionally refreshes via `?refresh=1`) available models for an agent CLI (`agy`, `claude`, `codex`). |
| `GET /api/agents/:agent/usage` | Returns usage limit windows reported by an agent CLI, if available. |
| `GET /api/tabs` | Lists all open persistent agent tabs, `activeTabId`, and `closedTabs`. |
| `POST /api/tabs` | Creates a new persistent tab (`agent`, `cwd`, `permissionMode`, optional `title`, optional `model`, optional `systemPrompt`, optional `shellMode` `"command"` \| `"pty"` for shell tabs). Returns HTTP `409` when the VM already has 10 or more open tabs. |
| `GET /api/tabs/closed` | Lists recently closed tabs retained for revival (up to 50 tabs for 24 hours). |
| `POST /api/tabs/closed/:id/revive` | Reopens a recently closed tab and returns `{tab, messages, artifacts, closedTabs}` (HTTP `409` if 10 tabs are already open; `404` if expired or missing). |
| `PATCH /api/tabs/:id` | Renames a tab (`title`), changes its working directory (`cwd`), updates its tool `permissionMode`, changes its `model` (pass `null` or `""` to clear), updates its `systemPrompt` (pass `null` or `""` to clear), or sets its task `status` (`"done"` / `"idle"`). |
| `DELETE /api/tabs/:id` | Stops any active turn, closes/archives a persistent tab, and returns `{ok, closedTab, closedTabs}`. |
| `GET /api/tabs/:id/messages` | Fetches full message/tool/thinking transcript and tab `artifacts[]` for a tab (`{tab, messages, artifacts}`). Messages linked to HTML artifacts also carry `message.artifacts[]`. |
| `POST /api/tabs/:id/messages` | Sends or queues a prompt on a non-PTY tab (with optional `overridePermissionMode`, optional `attachments` list of uploaded image IDs, and optional `skills`: `[{id, name, instructions}]` up to 5 per message, `id` matching `^[a-z0-9][a-z0-9_-]{0,63}$`, non-empty `name` ≤ 80 chars, non-empty `instructions` ≤ 16384 bytes, no duplicate IDs, rejected on shell tabs; returns `400` on invalid input or interactive PTY tabs). `text` may be empty only when `attachments` are provided (skills alone cannot send an empty prompt). Skill instructions are injected into the agent CLI prompt for that turn only (`<active_skills>`); stored `userMessage` and `queuedMessage` payloads keep clean `text` and lightweight `skills: [{id, name}]` metadata (omitted when empty). Returns `{userMessage, assistantMessage}` when started immediately, or `{queued: true, queuedMessage, tab}` when queued behind an active turn. |
| `DELETE /api/tabs/:id/queue/:item` | Removes a queued message from a tab before it runs and returns `{ok, tab}`. |
| `POST /api/tabs/:id/attachments` | Uploads one image (raw request body; PNG, JPEG, GIF, WebP, or BMP, at most 8 MB) into `~/.agents-term/agents_tabs/<tabId>/attachments/` and returns `{attachment: {id, name, mimeType, bytes, path}}`. The agent receives the file paths in its prompt. Not available on shell tabs. |
| `GET /api/tabs/:id/attachments/:attachmentId` | Downloads an uploaded image for rendering in the chat transcript. |
| `POST /api/tabs/:id/artifacts` | Registers a self-contained UTF-8 HTML artifact (`{html, title?, messageId?}`; max 2 MB, max 50 per tab) under `~/.agents-term/agents_tabs/<tabId>/artifacts/` and returns `{artifact: {id, tabId, messageId, title, mimeType, bytes, sha256, createdAt, gistId, gistUrl}}`. If `title` is omitted, extracts `<title>` or defaults to `"HTML Artifact"`. If `messageId` is omitted, auto-links to the tab's active streaming assistant message when present. Broadcasts `artifact_created` (and `message_updated` if linked). Agents can also call `agentsterm-daemon artifact create --title "..." --file <path>` (using injected `$AGENTSTERM_TAB_ID` / `$AGENTSTERM_MESSAGE_ID`). |
| `GET /api/tabs/:id/artifacts` | Lists all HTML artifacts for a tab (`{artifacts: [...]}` ordered oldest-to-newest by `createdAt`). |
| `GET /api/tabs/:id/artifacts/:artifactId` | Returns metadata for one HTML artifact (`{artifact: {...}}`). |
| `PUT /api/tabs/:id/artifacts/:artifactId` | Replaces the HTML of an existing artifact (`{html, title?, messageId?}`; same size limit), keeping its `id`, `messageId` and `createdAt`. Sets `updatedAt` and a new `bytes`/`sha256`, keeps the title unless `title` is given, and clears `gistId`/`gistUrl` (the published Gist would show the old content). Every message that already shows the artifact is refreshed, the reply being written (`messageId`, or the tab's active turn) also gets it, and `artifact_updated` is broadcast. Returns `{artifact: {...}}`; `404` for an unknown artifact. |
| `GET /api/tabs/:id/artifacts/:artifactId/content` | Downloads the raw UTF-8 HTML of an artifact with `Content-Type: text/html; charset=utf-8`, `X-Content-Type-Options: nosniff`, `Content-Security-Policy: sandbox; default-src 'none'`, `Content-Disposition: attachment; filename="<slug>.html"`, and `Cache-Control: private, no-cache` (the HTML can be replaced with `PUT`; compare `sha256` to detect a new version). |
| `POST /api/tabs/:id/artifacts/:artifactId/publish-gist` | Publishes an HTML artifact as a Secret GitHub Gist via `gh gist create` (`{force?: false}`). Returns `{artifact, gistId, gistUrl, alreadyPublished}` and persists `gistId`/`gistUrl` (broadcasting `artifact_updated` and `message_updated` when newly published). Returns `503` (`gh_not_installed` \| `gh_not_authenticated`) when `gh` is unavailable or unauthenticated, or `502` (`gist_publish_failed`) on publish errors. |
| `POST /api/tabs/:id/interrupt` | Sends interrupt (`SIGINT`/`SIGTERM`) to a running agent turn on a non-PTY tab; optionally accepts `processQueue`, `text`, `overridePermissionMode`, `attachments`, and `skills` (same validation rules as `POST /api/tabs/:id/messages`, requiring `text` or `attachments` when `skills` is non-empty) to immediately run the next message, and returns `{ok, tab}`. |
| `POST /api/tabs/:id/stdin` | Writes `{data?, eof?}` to the stdin of an active non-PTY command/agent turn and returns `{ok: true}` (returns `409` if no running process accepts stdin, or `400` on PTY tabs or empty payloads). |
| `POST /api/tabs/:id/read` | Marks a tab as read and returns `{ok: true}`. |
| `WS /api/tabs/:id/pty?afterSeq=...&sessionId=...&cols=...&rows=...&restart=1` | Per-tab authenticated interactive PTY stream for `shellMode: "pty"` tabs. Optional `restart=1` (or `restart=true`) spawns a fresh PTY session on connect instead of attaching to an existing (possibly exited) one. Binary server frames carry an 8-byte big-endian `u64` byte offset followed by raw PTY output; binary client frames write raw input bytes; text JSON frames handle `ready`, `replay_end`, `exit`, `error`, `resize`, and `restart` (see [Interactive PTY Architecture](pty-architecture.md)). |
| `GET /api/fs?path=...` | Lists directories on the VM for the New Tab directory browser. |
| `POST /api/debug/dumps` | Uploads an Android debug dump (`events.ndjson`, `state.json`, `logcat.txt`, `crash.txt`, optional `screenshot.png`) into `~/.agents-term/debug-dumps/` and updates the `latest` symlink. |
| `GET /api/debug/dumps` | Lists recent Android debug dump folders stored on the VM. |
| `GET /api/app/status` | App state reporter: reports whether a connected app has remote inspection (`ready`) and remote control (`controlReady`) enabled. |
| `POST /api/app/command` | App state reporter: relays `{command, args, timeoutMs}` to the connected app over WebSocket and returns its result (used by `agents_term_app_cli` / `agentsterm-daemon app`). |
| `WS /ws?token=...` | Real-time stream of `snapshot` (`{type, server, tabs, activeTabId, closedTabs, throughput, ts}`), `tab_created` (`{type, tab, closedTabs?}`), `tab_updated`, `tab_deleted` (`{type, tabId, closedTab, closedTabs}`), `message_created`, `message_delta`, `tool_update`, `message_updated`, `artifact_created` (`{type, tabId, artifact}`), `artifact_updated` (`{type, tabId, artifact}`), `model_throughput` (`{type, throughput: [{agent, model, tokensPerSecond, expiresAt}]}`), and `daemon_update_status` (`{type, update, ts}`) events. Clients may send `send_stdin` (`{type: "send_stdin", tabId, data?, eof?}`), `app_hello`, and `app_state_response` frames, and the daemon sends `app_state_request` frames (see [Live Debugging](live-debugging.md)). |

## Related Docs

- [Architecture](architecture.md) — `$HOME/.agents-term/` storage layout and single-writer ownership rules
- [Interactive PTY Architecture](pty-architecture.md) — PTY daemon subsystem, WebSocket replay protocol, `libghostty-vt` JNI bridge, and mobile terminal UI
- [VM Daemon Setup & Operations](vm-daemon.md) — installation, service lifecycle, and CLI commands
- [Live Debugging](live-debugging.md) — `app_hello` / `app_state_*` protocol and `agents_term_app_cli` usage
