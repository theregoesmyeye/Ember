# Ember

A personal assistant that runs on your phone. Actually on your phone. The model lives there, thinks there, and answers there. No cloud, no account, no subscription, no "we value your privacy" page written by lawyers who value your data.

When there's no internet, Ember knows it, says so, and turns off the parts that need it instead of spinning forever and lying to you. ✨R E V O L U T I O N A R Y✨

## What it does

- Chats with an on-device Gemma model (`.litertlm`), streamed like a real conversation
- Builds its own interface mid-reply — buttons, sliders, cards — because plain text is for tax forms
- Tools: notes, memory, reminders, files, calculator, device info
- Online, when online: web search, page fetch, weather. Gated, labeled, and honest about it
- First-run onboarding: your name, Ember's vibe, your weather city, optional Whisper voice, the model. Skippable, re-runnable from Settings
- Share text into Ember from any app; attach documents and ask questions with citations
- Voice input via downloadable Whisper models (tiny/base/small), transcribed on-device
- Big downloads (model, Whisper, updates) run in the background with resume and retries; leave the app, she keeps fetching
- Calendar, contacts, clipboard, and notification summaries — permissions asked only when first used, never at install
- Plugin tools: define your own HTTP endpoints for the model to call
- Editable persona/memory files, because your assistant should remember what *you* told it, not what a server farm inferred

## Screenshots

![Ember building dinner-choice buttons mid-reply](docs/screenshots/dinner-buttons.png)

*Asked for dinner ideas, got an interface. The buttons are real, the indecision is yours.*

## What it doesn't do

- Phone home
- Sell you a premium tier
- Pretend a search happened when it didn't
- Work offline by magic — the model is ~2.9 GB, download it once, then it's yours

## What it could do

- Voice in, voice out, so you can argue with it hands-free like nature intended
- See images, once a vision model fits in a phone without melting it
- Wake-word summoning, because tapping an icon is so 2019
- Remember across devices without a cloud — sync like it's 2005, cable and all
- Bigger models as phones get less embarrassing
- Whatever you fork it into. It's public. Go be weird

None of that's promised, dated, or roadmapped. It's a list of ways this could get better, written by someone who knows better than to put dates on it.

## Install

Grab the APK from Releases. Install it. Import or download the model. That's the whole ceremony.

Updates: Ember checks GitHub Releases and offers the new APK when one exists. You tap, it installs over the top. No store, no account, no 47-step ritual.

Play Protect may call Ember "potentially harmful." Translation: sideloaded, debug-signed, and allowed to install its own updates. Unvetted, not infected. **More details → Install anyway.**

## Troubleshooting

### "Restricted setting" when enabling notification access

Android 13+ doesn't let sideloaded apps have the sensitive permissions — notification access, accessibility, that class of thing — until you explicitly un-restrict them. It's sideload protection doing its job, not Ember misbehaving. The toggle will just refuse, possibly with a dialog saying the setting is restricted. The fix is a one-time ritual:

1. Try to enable notification access for Ember (Settings → Notifications → Device & app notifications, or Ember's own Settings → Notification summaries → Enable). Get blocked. This step matters — the un-restrict option only appears after Android has seen you try.
2. Go to **Settings → Apps → Ember**.
3. Tap the **⋮ menu** (top right) → **Allow restricted settings**.
4. Authenticate (PIN/fingerprint/face — Android wants proof you're you).
5. Go back to Ember → Settings → Notification summaries → Enable, and grant notification access. It'll work this time.

Same dance applies to any other restricted permission Android refuses a sideloaded app. Once allowed, it stays allowed for that install; a fresh sideload may need the ritual again. Store installs (F-Droid, if/when) don't get restricted, because the store vouched for them. Nobody vouched for this APK. You did, just now, with your fingerprint.

## Updates

Newest first. The changelog is honest; the version numbers are aspirational.

- **v2.1.2** — Import fix: pending imports were saved with a `.pending` suffix, and LiteRT-LM judges a model by its filename extension, so every import since v1.7 failed validation as "unsupported or unknown file format" no matter how good the file was. Pending imports are `.litertlm` now, with a header check that gives a human error for wrong files. Your model was never broken; its name tag was.
- **v2.1.1** — Crash fix: background downloads posted their foreground notification to a notification channel that was never created, and Android responds to that with immediate death during onboarding. Channel is created first now, and download failures degrade to a FAILED state instead of taking the app with them.
- **v2.1** — Background downloading for everything: model, Whisper, and update APKs fetch in a foreground service with progress/cancel notifications, Range resume, and retry-with-backoff, so leaving the app or a network hiccup no longer murders a download at 11%. Notification permission is asked lazily on first download, not at cold start. Also evicted ~5 MB of sherpa-onnx native libs the Kotlin API never loads. Tool cards now stay anchored to the turn that produced them instead of haunting the bottom of the chat. Onboarding gained an optional Whisper voice step — skip it and the mic uses Android's recognizer; enable it and the model downloads in the background.
- **v2.0** — The usefulness bundle: share target, Whisper voice-in (pick tiny/base/small, download once, transcribe offline), stop button, document Q&A with chunk citations, clipboard/calendar/contacts/notification tools (permissions asked only when first used), KV-cache reuse so she stops re-reading the whole prompt every turn, and user-defined plugin HTTP tools. She also stopped introducing herself mid-reply.
- **v1.9** — Ember is no longer hardcoded to one specific human. Onboarding for name/vibe/weather city/model, generic defaults, flame icon, F-Droid prep in the repo. Existing installs keep their persona; nobody gets wiped.
- **v1.8.1** — Updater learned manners: release #18 is not version 18, and now it says so.
- **v1.8** — Self-updater via GitHub Releases. Ember now nags you herself, no store required. Public repo, README with opinions, MIT license.
- **v1.7.1** — Killed the placeholder leak. She no longer narrates her own plumbing.
- **v1.7** — Performance + bug squash from a full audit: prompt diet, tool JSON actually parses, engine races, download corruption guards, reminders survive reboot, release build 62.7→22.8 MB.
- **v1.6** — Streaming curtain: raw ui/tool JSON no longer shown being born.
- **v1.5** — Generative UI: buttons, sliders, cards mid-reply.
- **v1.4** — Keyboard/drawer fixes, tool parser learned function-call syntax.
- **v1.3** — Import progress bar, because copying 2.9 GB silently looks like doing nothing.
- **v1.2** — Calculator grew up, engine backend honesty.
- **v1.1** — Kotlin 2.4 so LiteRT-LM would speak to us.
- **v1.0** — Born: offline Gemma chat, tools, persona files, offline gating.

## Requirements

- Android phone, arm64, enough free space for a small language model and your dignity
- Patience for exactly one model download

## Colors

Charcoal, amber, red. No blue. Blue had its chance.

## F-Droid

Prepared, not yet submitted. Store metadata lives in `fastlane/`, the draft fdroiddata recipe in `fdroid/`, and the honest blocker list in [FDROID.md](FDROID.md). The F-Droid build compiles the self-updater out (`-Pfdroid=true`) because F-Droid updates its own apps, as is right and proper. The Gemma model is declared as a non-free asset up front: the app is MIT, Google's weights are Google's.

## Credit where it's due

Ember stands on other people's work, like everything else:

- [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) — the runtime that actually runs the model on-device
- [Gemma](https://ai.google.dev/gemma) — Google's open model family; Ember ships ready for Gemma 4 E2B in `.litertlm` form via [litert-community](https://huggingface.co/litert-community) on Hugging Face
- [Jetpack Compose](https://developer.android.com/compose) + AndroidX — the UI, including the parts Ember generates itself
- [Kotlin](https://kotlinlang.org) — the language, and the reason the comments can be this dry
- [DuckDuckGo](https://duckduckgo.com) HTML search and [Open-Meteo](https://open-meteo.com) weather — the online tools, both free and keyless, as the gods intended
- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) + [Whisper](https://github.com/openai/whisper) — on-device voice transcription, weights MIT, runtime Apache-2.0
- GitHub Actions — builds every release so nobody has to own a build machine

If Ember ever makes you money, go donate to one of them. If it breaks, that's on us.

## License

MIT — see [LICENSE](LICENSE). Do what you want. If it breaks, you get to keep both pieces.
