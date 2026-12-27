# PDF Toolkit for Android

Native Kotlin app: viewer first, editing as a mode, Merge & Pages. Scope, milestones and decisions: `docs/MOBILE_BRIEF.md`. Current state, blockers and next steps: `docs/STATUS.md` (update it when a step lands). Work on one milestone at a time; its gate decides when it is done.

## Android app

### Commands

```bash
scripts/check.sh                          # the one check before calling work done (from M0)
scripts/export-goldens.sh                 # regenerate fixtures/ and golden/ from ~/pdf_editor (--check: compare only)
./gradlew :core:test                      # pure-Kotlin engine tests on the JVM
./gradlew :app:compileDebugKotlin         # type-check the app
./gradlew :app:testDebugUnitTest          # Robolectric, Compose UI and Roborazzi tests
./gradlew :app:assembleDebug              # debug APK
scripts/build-apk.sh                      # checks JDK and SDK, builds the APK into release/pagepatch-<variant>.apk (--variant release, --install, --lint)
scripts/build-deb.sh                      # checks JDK and packaging tools, builds the desktop .deb into release/ (--variant release, --smoke-test, --install)
```

One test class: `./gradlew :core:test --tests '*ModelGoldenTest'`.

There is no device here: give the user `adb install -r <apk path>` and mark device-only behaviour "verify on a device".

### Modules

- `core`: pure Kotlin, no `android.*` or `androidx.*` imports. The port of `~/pdf_editor/packages/pdf-core` and `packages/shared`, plus the pixel algorithms of the web editor (`rasterGrid.ts`, `background.ts`, `detectSkew`) on plain `IntArray` pixels.
- `ui`: Kotlin Multiplatform (Android and `jvm("desktop")`): the app logic (`AppState`), the screens both apps show and their texts in `src/commonMain/composeResources` (Compose resources fill in only `%1$s` and `%1$d`). Platform calls go through `Platform.kt`'s expect/actual functions.
- `app`: Android's own parts (intents, pickers, sharing, printing, recent files, the crash guard, PdfRenderer, system fonts). Depends on `ui` and `core`; `core` never depends on `app` or `ui`.
- `desktop`: the Linux app over `ui` (Skia page renderer, file dialogs, recent list), packaged by `scripts/build-deb.sh`.
- Algorithms live only in `core`. If code in `app` computes PDF objects, geometry or pixels, move it to `core`.
- `core` reaches fonts only through `FontSource` and decodes images only through `ImageDecoder`; `app` and the JVM tests provide the implementations.

### Conventions

- The TypeScript engine in `~/pdf_editor` is the reference. A port step is done when its goldens in `golden/` match: page models equal as JSON, edit output byte-identical where no font is embedded.
- Never edit `golden/`, `fixtures/` or `core/src/main/resources/com/pagepatch/core/data/` by hand. Regenerate them with `scripts/export-goldens.sh`; a diff there needs the owner's OK.
- Test data comes only from `fixtures/`.
- Parsing, rendering, analysis, edits and saving run off the main thread and can be cancelled.
- Every edit is one op in the op list; the full list is re-applied to the original, as on the server.
- Layouts follow the window width (under 600, 600 to 839, 840 dp and up), never the device type.
- Every action works by touch and by mouse and keyboard.
- Behaviour that only a device can show is reported as "verify on a device".

### Guardrails

- No WebView and no JS runtime.
- No INTERNET permission and no network request.
- No orientation lock: no `screenOrientation`, no `requestedOrientation`.
- No new dependencies without asking. mupdf (AGPL) is excluded, as in the web version.
- `~/pdf_editor` is read-only reference code.
