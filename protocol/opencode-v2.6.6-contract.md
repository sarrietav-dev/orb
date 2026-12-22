# OpenCode `v2.6.6` Verified HTTP/SSE API Contract

Verified directly against installed `opencode v2.6.6` (`npm:@opencode/cli@2.6.6`) on 2026-12-22 via `opencode serve --hostname 127.0.0.1 --port <ephemeral>` and `/openapi.json`.

- **OpenAPI Version**: `3.1.0` (`opencode HttpApi`, 175 paths under `/api/*`).
- **Authentication**: HTTP Basic Auth is **enabled by default** (`Authorization: Basic base64("opencode:<server password>")`). The server prints `server password <43-char-secret>` to stdout on startup. Unauthenticated `/api/*` and `/openapi.json` return HTTP `401`.
- **Isolated Config**: Setting `OPENCODE_CONFIG_DIR=<tmp>` and running with `cwd=<tmp>` isolates MCP servers and permission rules without touching `~/.config/opencode/opencode.json`.

## Verified Core Endpoints

| Purpose | Method & Path | Verified Schema / Notes |
|---|---|---|
| Create session | `POST /api/session` | `{ title?, agent?, model?: { providerID, id, variant? }, location?, permissions?: Permission.Rule[] }` -> `{ data: Session.Info }` |
| Get / list sessions | `GET /api/session`, `GET /api/session/{sessionID}` | Authoritative session state |
| Submit prompt | `POST /api/session/{sessionID}/prompt` | `{ text, files?, agents?, skills?, delivery?, resume? }` -> `{ data: Session.Inbox.User }` |
| Interrupt / abort | `POST /api/session/{sessionID}/interrupt` | `{}` -> interrupts active turn |
| List messages | `GET /api/session/{sessionID}/message` | Message history |
| List MCP servers | `GET /api/mcp` | `{ location, data: [{ name, status: { status: "pending" \| "connected" \| ... } }] }` |
| List pending permissions | `GET /api/session/{sessionID}/permission` | `{ data: Permission.Request[] }` |
| Create permission check | `POST /api/session/{sessionID}/permission` | `{ action, resources: string[], metadata? }` -> `{ data: { id, effect } }` |
| Reply to permission | `POST /api/session/{sessionID}/permission/{requestID}/reply` | `{ decision: "once" \| "always" \| "reject", message? }` |
| Clarification / forms | `GET/POST /api/session/{sessionID}/form`, `POST .../form/{formID}/reply` | Structured questions/clarifications |
| Real-time event stream | `GET /api/event` | `text/event-stream`, JSON `data:` containing `{ id, created, type, data, durable?: { aggregateID, seq, version } }` |

## `Permission` Schemas
- `Permission.Effect`: `"allow" | "deny" | "ask"`
- `Permission.Reply`: `"once" | "always" | "reject"`
- `Permission.Rule`: `{ action: string, resource: string, effect: Permission.Effect }`

## Observed `v2.6.6` SSE Event Types
- **Lifecycle**: `server.connected`, `session.created`, `session.inbox.enqueued`, `session.inbox.delivered`, `session.execution.started`, `session.execution.succeeded` (plus retry `session.retry.scheduled`)
- **Tool execution**: `session.tool.input.started`, `session.tool.input.ended`, `session.tool.called`, `session.tool.progress`, `session.tool.success`, `session.tool.failed`
- **Visible text**: `session.text.started`, `session.text.delta`, `session.text.ended`
- **Hidden reasoning (MUST NOT expose to Orb UI)**: `session.reasoning.started`, `session.reasoning.delta`, `session.reasoning.ended`
- **MCP**: `mcp.status.changed`, `mcp.resources.changed`

## Important `v2.6.6` Behaviors Discovered in Phase 0
1. **Code-Mode / Tool Search wrapper**: Tool calls on `v2.6.6` may pass through an internal search wrapper (e.g. `return search({ namespace: "orb_spike" });`) before calling the underlying MCP tool. Host event normalization must map user-friendly status messages from observed tool events without dumping raw internal `code` payloads.
2. **SDK Decision**: `@opencode/sdk@2.6.6` exists on npm and runs OpenCode's Effect 4.1.0 HTTP router in-process (`@opencode-ai/sdk` is older `1.19.6`). For Phase 0 (and recommended for Phase 1+ host service), Orb uses a **thin zero-dependency typed HTTP/SSE adapter** against the verified loopback `opencode serve` v2 API with Basic Auth, avoiding tight coupling to Effect 4.1.0 internals.
