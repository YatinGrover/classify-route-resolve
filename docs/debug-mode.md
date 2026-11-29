# Debug mode

With `crr.debug.enabled=true` the chat shows a **Debug** switch. With it on, every turn ends with a
`debug` event: the turn's steps and the server log lines it produced, rendered as a timeline.

- **Steps** (`debug/ChatTrace`) — keyed by session id, because a turn hops between the request thread,
  an RxJava IO thread and the Gemini client's threads. Stages: `TURN CLASSIFY ROUTE TREE TOOL LLM
  VALIDATE REPLY ERROR`. Each step can carry a payload: the classifier request and response, the router
  rule that fired, tool arguments and results, each model call's tokens and function calls, the
  validator's unbacked figures, or a root cause. Every step is also logged (`com.crr.engine.trace`,
  prefixed with the session id), so the panel and the log are the same record.
- **Server log** (`debug/LogTail`) — the last 1,500 lines from the engine, ADK, the Gemini client and the
  MCP SDK, filtered to the turn's time window and session; lines tagged with another session never show.
- **Check connections** — `GET /v1/chat/diagnostics` probes Jev with one tiny classification and Gemini
  by its model metadata (no generate quota); `?generate=true` spends one real request.
- `GET /v1/chat/sessions/{id}/trace` keeps the last 10 turns per session.

## Root causes

`debug/RootCause` turns a failed turn's exception into a named cause and a message the user can act on.
The patterns are the failures actually seen against the live APIs:

| Code | Seen as | The user gets |
| --- | --- | --- |
| `QUOTA` | 429 / `RESOURCE_EXHAUSTED` (with the limit and retry time parsed out) | "usage limit for this minute" + chips |
| `MODEL_RETIRED` | "no longer available to new users" | "misconfigured" + chips |
| `BAD_KEY` | `API_KEY_INVALID` | "not connected" + chips |
| `MODEL_404` | 404 for the model or endpoint | "not reachable" + chips |
| `TIMEOUT` | no reply within `crr.llm.turn-timeout-seconds` | "took too long" + chips |
| `CALL_BUDGET` | `LlmCallsLimitExceededException` | "needed more AI steps than one turn allows" |
| `CLASSIFIER_DOWN` | `ClassifierUnavailableException` | "couldn't read that message" + chips |

When the failing route has a templated answer, the user gets that instead, with a notice naming the code.

## Gemini streaming

Gemini 3.x models answer 404 on the non-streaming `generateContent` endpoint for some keys, so the
agents use `streamGenerateContent`. ADK's tool loop expects one response per model call, so
`agent/StreamMergingGemini` merges the streamed chunks — parallel function calls arriving in separate
chunks, and text fragments — into one response before handing it to ADK.
