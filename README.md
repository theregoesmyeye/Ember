# Ember

A full personal-assistant clone whose brain is **Gemma 4 E2B running on-device via
LiteRT-LM** (`.litertlm`), and which is **connectivity-aware**: when the
phone is offline, online functions are blocked — in the UI, in the tool
layer, and in the system prompt, so the model can't hallucinate browsing.

Package: `com.lilithivey.ember` · Version 1 / 1.0 (rule: +1 code,
+0.1 name per release) · Charcoal/amber/red. No blue. Obviously.

## What's real in v1

| Surface | Status |
|---|---|
| Chat with Gemma 4 E2B, streamed | Real (LiteRT-LM `sendMessageAsync` flow, delta-normalized) |
| Conversation list/history | Real (JSON files in app storage) |
| Persona/memory files (SOUL/USER/MEMORY.md) | Real, editable in-app, injected per turn (capped) |
| Memory search | Real, keyword over persona + notes |
| Model download (E2B, 2.58 GB, resumable) | Real, blocked when offline |
| Import any `.litertlm` | Real, separate slot, load-validated, falls back to stock on failure |
| GPU → CPU pin + Retest GPU | Real, TheRealEve pattern (per-OS-build fingerprint pin) |
| Offline tools | Real: notes, memory search/add, reminders (AlarmManager + notification), workspace file list/read, device/battery info, calculator, datetime |
| Online tools | Real: web search (DuckDuckGo HTML, no key), URL fetch + text extract, weather (Open-Meteo, no key) |
| Offline blocking | Real, three layers: banner + disabled buttons, tool-layer gate, system prompt tells model it's offline |
| Tool calling | Real but humble: JSON fenced-block protocol, max 3 rounds, visible tool cards |
| Temperature / top-K | Real (SamplerConfig per conversation) |
| Sidebar drawer, tools/memory/settings screens | Real |

## What's stub / not here

- No subagents, no browser automation, no email/calendar connectors —
  those need cloud services or accounts; E2B on a phone is not doing that.
- No voice, no image generation, no vision input (E2B file here is loaded
  text-only; TheRealEve's vision tiers were not ported).
- No queued online requests (considered; skipped for v1 — offline tools
  fail loudly instead of silently queuing).
- Reminders are inexact (setAndAllowWhileIdle) to avoid the exact-alarm
  permission saga; expect minutes-level drift under Doze.
- Context: 4096-token engine cap, persona capped ~4.5k chars, last 12
  messages folded in. Long chats will forget early turns. MEMORY.md is
  the durable brain; teach the model to use `memory_add`.

## E2B tool-calling honesty

Gemma 4 E2B is a 2B-class model. It will sometimes emit malformed JSON,
call tools it doesn't need, or answer without calling one it does. The
parser is strict (fenced ```tool block only), the loop caps at 3 rounds,
and tool cards show exactly what ran — including blocked-offline calls.
Expect "usually works," not "agent-grade."

## Model

Stock: `gemma-4-E2B-it.litertlm` (2.58 GB) from
`litert-community/gemma-4-E2B-it-litert-lm` on Hugging Face — same file
and URL TheRealEve uses, verified from its ModelDownloader. Plain
filename = Android; `-gpu`/`-web` variants are browser builds, do not
import those. Import slot accepts any `.litertlm` >50 MB and validates
by loading; a bad import falls back to stock instead of bricking chat.

## Build / install

CI (GitHub Actions, `.github/workflows/android.yml`) builds a debug APK
signed with the stable debug keystore (secret `DEBUG_KEYSTORE_BASE64`,
same as TheRealEve) and attaches it to a Release. No unit-test step, per
Amy's standing rule. The workflow file must be committed by Amy — the
GitHub connector lacks Workflows permission.

Local: needs `debug.keystore` at repo root (or delete the debug
signingConfig), JDK 17, `./gradlew assembleDebug`.

First run: Settings → Download E2B (online, 2.58 GB, resumable) or
Import `.litertlm` from storage. Then chat. Airplane mode is a feature
test: banner appears, online buttons disable, model says it's offline.

## Architecture

- `Connectivity.kt` — ConnectivityManager callback → StateFlow<Boolean>
  (VALIDATED internet only; captive portals don't count as online).
- `LlmEngine.kt` — LiteRT-LM engine, GPU/CPU ladder, streaming, retry-on-CPU.
- `ModelStore.kt` — download/import slots, progress, status.
- `Stores.kt` — chats, persona, workspace/notes, memory search.
- `Tools.kt` — tool protocol, offline + online tools, offline gate, reminders.
- `ContextAssembler.kt` — system prompt + history trimming.
- `ChatViewModel.kt` — send/tool loop, model actions.
- `MainActivity.kt` — Compose UI, drawer, banner, screens.

Code comments are deadpan/sardonic per house style. CI green and
on-device behavior are unconfirmed until Amy installs it — no local
Android SDK compile was available when this was written.
