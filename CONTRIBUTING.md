# Contributing

PRs welcome. Blue is not.

## House rules

- **Colors:** charcoal, amber, red. No blue accents, links, buttons, or backgrounds. Blue had its chance.
- **Comments:** deadpan, sardonic, sarcastic. If a comment reads like a corporate style guide wrote it, rewrite it.
- **One push.** Finish the whole change, then push once. Intermediate commits burn CI runs and everyone's patience.
- **Offline honesty:** if a feature needs the internet, it must know when there isn't any, say so, and shut up gracefully. No spinners pretending.
- **No subscriptions, no accounts, no phone-home.** Ever. That's the whole point of the app.
- **The banned word** stays out of the codebase, UI, prompts, and docs. You know the one. If you don't, grep will tell you when CI does.

## Before you push

- Bump `versionCode` +1 and `versionName` +0.1.
- Kotlin DSL comments are `//`, not `#`. Yes, that shipped once. No, we don't talk about it.
- Test on a real phone if you can. A green build is a rumor; a working install is evidence.

## Issues

Bug reports with steps to reproduce get fixed. Bug reports that say "it's broken" get a polite request for steps to reproduce, which is the same thing with extra waiting.
