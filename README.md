# PagePatch

An offline PDF viewer and editor for Android. It opens as a viewer; editing is a mode you switch on in place. Merge & Pages combines files and rearranges pages. The app has no network permission, no WebView and no JavaScript runtime.

Runs on Android 8.0 (API 26) and up: phones, tablets, foldables, Chromebooks, DeX and desktop windows.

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
