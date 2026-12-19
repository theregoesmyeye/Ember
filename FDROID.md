# Ember on F-Droid: submission checklist

Status: prepared, not submitted. F-Droid builds apps themselves from
public source and signs with their key. You do not upload an APK; you
send a merge request to fdroiddata and survive review.

## Already done in this repo

- Public source, MIT LICENSE in root.
- Fastlane metadata: `fastlane/metadata/android/en-US/` (title, short
  and full description, changelogs for versionCodes 11, 12, and 13).
- Draft fdroiddata recipe: `fdroid/com.lilithivey.ember.yml`.
- Self-updater compiled out for F-Droid builds: pass `-Pfdroid=true`
  (the recipe does via `gradleprops`). That flips
  `BuildConfig.SELF_UPDATE` to false, hides the update UI, and swaps
  `REQUEST_INSTALL_PACKAGES` out of the manifest. A product flavor
  was considered and rejected: flavors rename every CI output path
  and would break the GitHub workflow for zero functional gain.
- Release signing no longer requires `debug.keystore` to exist, so a
  clean F-Droid build server can build unsigned and sign its own.

## Blockers, ranked

1. **No Gradle wrapper in the repo.** CI regenerates it every run,
   which is fine for GitHub and useless for F-Droid, whose build
   server runs `./gradlew`. Amy: generate the wrapper once
   (`gradle wrapper --gradle-version 9.3.1`) and upload `gradlew`,
   `gradlew.bat`, and `gradle/wrapper/` (the jar is binary, the text
   push tool cannot carry it) via the GitHub web UI.
2. **No version tags.** Release tags are currently `v<run number>`
   (v18 etc.), which mean nothing to F-Droid. Tag each release commit
   `v<versionName>` (e.g. `v1.9`) - `UpdateCheckMode: Tags` and
   `AutoUpdateMode: Version v%v` depend on it. Decide whether the
   workflow also creates these tags or Amy tags by hand; the workflow
   file is Amy's to change. Note the existing run-number tags will
   confuse tag scanning until version tags exist alongside them.
3. **Bleeding-edge toolchain.** AGP 9.1.1, Kotlin 2.4.21,
   compileSdk 36.1, Gradle 9.3.1. F-Droid's build server may not
   have these yet; expect the first MR build to fail on tooling and
   either wait or pin down. This is the most likely silent killer.
4. **Gemma model license.** App code is MIT; Gemma weights are under
   Google's Gemma terms, not a free license, and the app is fairly
   useless without a model. Declared as `NonFreeAssets` in the
   recipe. Download is explicit opt-in and user-import of any
   .litertlm is supported, which helps. A reviewer could still say
   the core function depends on non-free assets. That argument is
   theirs to make; ours is honesty up front.
5. **LiteRT-LM native libraries.** `litertlm-android` 0.18.0 from
   Google Maven (a trusted repo) is Apache-2.0, but ships prebuilt
   .so files not compiled from source in the build. Usually accepted
   from trusted Maven; the scanner may still ask questions.
6. **Screenshots and store icon are binary.** The launcher icon is
   a vector adaptive icon in the repo (flame on charcoal), so the
   app itself is covered. `images/icon.png` (512x512, the chosen
   flame artwork) and the dinner-buttons screenshot still need Amy
   to upload into `fastlane/metadata/android/en-US/images/`
   (icon.png and phoneScreenshots/1.png) via web UI.
7. **Project age.** F-Droid prefers a living project with some
   history (roughly three months is the folk rule). Ember is days
   old and very alive. Submitting now is allowed; expect "come back
   later" as a possible answer.
8. **Signing split.** F-Droid signs with their key, GitHub builds
   with the debug keystore. Users cannot update across the two.
   Reproducible builds plus `AllowedAPKSigningKeys` would fix that
   someday; not a submission blocker.

## Dependencies audit

All Apache-2.0, all from Google Maven / Maven Central (trusted):
AndroidX core/activity/lifecycle, Compose UI/Material3/icons,
kotlinx-coroutines, LiteRT-LM. No Firebase, no GMS, no ads, no
tracking, no proprietary SDKs. Material icons extended is Apache-2.0
and R8-shrunk; fine.

## Permissions, justified

- INTERNET / ACCESS_NETWORK_STATE: online tools, model download,
  offline detection. Gated and labeled in UI.
- POST_NOTIFICATIONS / RECEIVE_BOOT_COMPLETED: reminders that survive
  reboot, like reminders should.
- REQUEST_INSTALL_PACKAGES: GitHub build only; compiled out of the
  F-Droid build (see above).
- RECORD_AUDIO: Whisper voice-in, requested only on first mic tap
  with an explanation dialog. Audio never leaves the device when a
  Whisper model is downloaded; the system-recognizer fallback is
  labeled as possibly network-backed.
- READ_CALENDAR / READ_CONTACTS: schedule/contact lookup tools,
  requested only when first used, read-only.
- Notification listener: opt-in twice (Ember switch + Android
  grant), off by default, last 100 stored locally, clearable.
- sherpa-onnx (Whisper runtime): Apache-2.0, via JitPack (trusted
  repo per inclusion policy; expect .so scanner questions like
  LiteRT-LM). Whisper weights MIT, user-downloaded with size shown
  (tiny ~104 MB / base ~161 MB / small ~375 MB), delete/switch in
  Settings. No NonFreeAssets issue for voice; Gemma remains the
  declared one.

## Submission steps

1. Close blockers 1, 2, 6 (wrapper, v1.9 tag, store icon/screenshots).
2. Put the v1.9 tag commit hash into `fdroid/com.lilithivey.ember.yml`.
3. Fork gitlab.com/fdroid/fdroiddata, branch `com.lilithivey.ember`,
   copy the recipe to `metadata/com.lilithivey.ember.yml`.
4. Optionally test with fdroidserver in their Docker image:
   `fdroid build -v -l com.lilithivey.ember`.
5. Open MR titled `New App: com.lilithivey.ember`, answer reviewers,
   do not argue about anti-features we already declared.
6. After inclusion: every release gets a `v<versionName>` tag and a
   `changelogs/<versionCode>.txt`; auto-update does the rest.
