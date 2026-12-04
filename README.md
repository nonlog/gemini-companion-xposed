# Gemini Companion (LSPosed)

Modern **libxposed API 101+** module for **Gemini Android** (`com.google.android.googlequicksearchbox`), paired with the desktop [`gemini-companion.user.js`](https://github.com/nonlog/my_scripts/blob/master/gemini-companion.user.js) userscript:

1. **Native Compose Sidebar Projects**: Injects `Projects` (`ckup`), `+ New project` (`ckuo`), native folder items (`ckuv` with built-in Google icons: Folder, Code, Research, Work, Finance, Star), and expanded child conversations (`ckuw`) directly into Gemini's Jetpack Compose SideNav `LazyColumn` — with instant `SnapshotMutableState` recomposition, native long-press `Move to project` / `Remove from project` menu actions, and bi-directional **WebDAV sync** (`gemini-projects.json`).
2. **Stationary 5h / 7d Usage Quota Bar**: Anchors borderless `5h` and `7d` progress bars to the static sidebar footer between the account profile (`ULTRA` / `PRO`) and the `Settings` gear (`0px` scroll jitter), backed by direct `UsageLimitsViewModel` capture.
3. **Silent ViewModel Auto High Thinking (Chat Mode Only)**: Silently upgrades manual Chat models to `High` thinking level inside `ModeSelectorViewModel` with zero popup flash, while automatically skipping `Auto` and `Task` modes.
4. **Authentic Google Material 3 UI**: Google M3 Blue (`#0B57D0` / `#A8C7FA`, tonal `#D3E3FD` / `#004A77`), adaptive `#1A73E8` sparkle launcher/splash icon, and edge-to-edge in-window bottom sheets with full-sheet swipe-down-to-dismiss.

## Requirements

- Android 9+ (verified on OnePlus 12 / Android 17 API 37, Google App `17.80+`)
- Zygisk + LSPosed (libxposed API 101 / 102)
- Scope: `com.google.android.googlequicksearchbox` (Google App)

## Build

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
```
