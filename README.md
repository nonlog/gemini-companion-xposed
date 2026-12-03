# Gemini Companion (LSPosed)

Modern **libxposed API 101** module for **Gemini Android** (`com.google.android.googlequicksearchbox`), bringing the desktop [`gemini-usage-timeline.user.js`](https://github.com/nonlog/my_scripts/blob/master/gemini-usage-timeline.user.js) experience to Android:

1. **Sidebar Projects**: Adds a native-styled `Projects` pill and collapsible folder drawer inside the Gemini sidebar, supporting 8 Material 3 folder colors, multi-select chat assignment from recent conversations, instant in-drawer / deep-link switching, and **100% JSON compatibility** with the desktop userscript (import/export via clipboard or file picker).
2. **5h / 7d Usage Quota Card**: Mounts compact `5h` and `7d` usage progress bars in the sidebar footer gap between the account profile (`ULTRA` / `PRO`) and the `Settings` gear. Automatically captures live metrics from Gemini's native `Settings → Usage limits` screen and also supports background GraphQL `UsagePageQuery` refresh.
3. **Auto High Thinking (Chat Mode Only)**: Automatically upgrades manual models (`Hydrogen`, `Neon`, `Carbon`) to `High` thinking level in Chat mode while skipping Task mode (`Chat` / `Task` segmented toggle and `Complete` / `Running` / `Computer` Task pills).

## Requirements

- Android 9+ (tested on OnePlus 12 / Android 17 API 37)
- Zygisk + LSPosed (libxposed API 101)
- Scope: `com.google.android.googlequicksearchbox` (Google App)

## Build

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
```
