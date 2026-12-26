# PagePatch

An offline PDF viewer and editor for Android. It opens as a viewer; editing is a mode you switch on in place. Merge & Pages combines files and rearranges pages. The app has no network permission, no WebView and no JavaScript runtime.

Runs on Android 8.0 (API 26) and up: phones, tablets, foldables, Chromebooks, DeX and desktop windows.

## Table editing

Set up a table on the page, then edit its cells, rows and columns, scanned tables included.

| Setting up a table (1280 × 800) | Editing a cell (360 × 800) |
|---|---|
| ![The table setup step with the cell grid drawn over a table](docs/images/table-setup-mesh-1280x800.png) | ![The cell editor open on a phone-sized window](docs/images/table-cell-editor-360x800.png) |

The screenshots come from the Roborazzi tests (`app/build/outputs/roborazzi/`).

## Quick start

```bash
scripts/build-apk.sh            # debug APK in release/pagepatch-debug.apk
adb install -r release/pagepatch-debug.apk
scripts/check.sh                # all tests and the debug build
```

Needs JDK 17+ and an Android SDK with platform 36 (`ANDROID_HOME`).

## Docs

- [Features](docs/FEATURES.md): what the app does.
- [Development](docs/DEVELOPMENT.md): building, testing, scripts and test data.
- [Architecture](docs/ARCHITECTURE.md): modules and how the port is checked against the reference engine.
- [Product brief](docs/MOBILE_BRIEF.md): scope, milestones and decisions.
- [Status](docs/STATUS.md): where the work stands.
