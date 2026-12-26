# Development

## Requirements

- JDK 17 or newer.
- Android SDK with platform 36, `ANDROID_HOME` set.
- For regenerating test data only: the reference checkout `~/pdf_editor` (or `PDF_TOOLKIT_REF`) with its `pnpm install` done, and Node 20+.

## Commands

| Command | What it does |
| --- | --- |
| `scripts/check.sh` | Core tests, app tests, debug APK. Run it before calling work done. |
| `./gradlew :core:test` | Engine tests on the JVM. One class: `--tests '*ModelGoldenTest'`. |
| `./gradlew :app:compileDebugKotlin` | Type-check the app. |
| `./gradlew :app:testDebugUnitTest` | Robolectric, Compose UI and Roborazzi screenshot tests (about 20 minutes). |
| `scripts/build-apk.sh` | Checks the JDK and SDK, builds `release/pagepatch-<variant>.apk`. Options: `--variant release`, `--install`, `--lint`. |
| `scripts/size-check.sh` | R8 release build; fails above 15,000,000 bytes. |
| `scripts/export-goldens.sh` | Regenerates `fixtures/`, `golden/` and core's data tables from the reference. `--check` compares only. |
| `scripts/fetch-fonts.sh` | Downloads the pinned bundled fonts into `fonts/`. Only to change the set. |

Screenshots from the Roborazzi tests land in `app/build/outputs/roborazzi/`.

## Test data

- `fixtures/` holds the test PDFs, `golden/` the reference engine's output for them. Tests read only these.
- Never edit `fixtures/`, `golden/` or `core/src/main/resources/com/pagepatch/core/data/` by hand. Regenerate them, and get the owner's OK for any diff.
- New fixtures and golden cases are written by `scripts/goldens/export.mts`; the cases are listed in `scripts/golden-cases.json`.

## Rules

- `core` has no `android.*` or `androidx.*` imports. Algorithms live there; `app` does UI and Android I/O.
- Parsing, rendering, analysis, edits and saving run off the main thread and can be cancelled.
- No INTERNET permission, no network request, no WebView, no JS runtime, no orientation lock.
- No new dependencies without the owner's OK. mupdf (AGPL) is excluded.
- Behaviour only a device shows is reported as "verify on a device"; checklists are in `docs/STATUS.md`.
