# My Downloader

A lightweight, privacy-focused Android browser and high-speed media/file downloader built with Kotlin, AndroidX Views, and Material Design 3 — with zero telemetry or ad SDKs.

- **Package ID:** `com.mydownloader.browser`
- **Latest Release:** `v1.2` (`versionCode 3`)
- **Compatibility:** Android 8.0+ (`minSdk 26`, `targetSdk 37`)
- **License:** [GNU General Public License v3.0 (GPL-3.0-or-later)](LICENSE)

---

## Live Download Website

Download the signed release APK (`v1.2`, `4.65 MB`) directly from our GitHub Pages landing page:

**https://kunalyadawkunalyadaw42-debug.github.io/Mydownloader/website/**

---

## Key Features

### Multi-Tab Browser & Search
- **6 Search Engines:** Switch in one tap between **Google**, **Brave Search**, **DuckDuckGo**, **Bing**, **Ecosia**, and **Yahoo** from the top toolbar, overflow menu, or Settings.
- **Universal SafeSearch (`Off` / `Moderate` / `Strict`):** Automatically syncs native SafeSearch query parameters and browser cookies across all six search engines.
- **Chrome-Style Multi-Tab Switcher & Bookmarks:** Open and switch between live browser tabs (`TabsAndBookmarksBottomSheet`), bookmark pages persistently (`BookmarkManager`), browse search history (`BrowserHistoryActivity`), and toggle **Desktop Mode**.
- **Voice & File/Lens Inputs:** Runtime permission handling (`RECORD_AUDIO`, `CAMERA`) and `FileProvider`-backed file/camera selection inside WebView.
- **Renderer Crash Recovery:** Uses `onRenderProcessGone` to recover a crashed WebView renderer tab gracefully without terminating the app.

### Built-in Ad & Redirect Blocker
- Blocks known ad, tracker, popunder, and push domains in `WebView` (`AdBlocker`).
- Injects cosmetic DOM/Shadow DOM cleanup on non-search pages to remove fixed/sticky promo banners (`MutationObserver`).
- Blocks external app-launch hijack schemes (`intent://`, `vnd.youtube://`, `market://`) and unsolicited third-party YouTube redirects while keeping search engine domains completely functional.

### Fast Media & File Downloader
- **Draggable Floating Download Button:** Move the `Download` button anywhere on screen (persisted across sessions) so it never blocks page controls; automatically detects sniffed media and extractor-supported streams.
- **Queue & History Management:** Dedicated **Home**, **Queue**, **History**, and **Settings** tabs with pause, resume, cancel, concurrency configuration (`1`–`4` simultaneous downloads), and finished file history.
- **Parallel Downloads & Native Processing:** Multi-chunk HTTP downloading (`DownloadService`), fast HD video+audio `MediaMuxer` merging, and native C ARM LAME MP3 encoding (`128K` / `256K` via `TAndroidLame`).
- **Flexible Storage & Cookies:** Save directly to internal Downloads or pick a custom folder via Android Storage Access Framework (SAF), plus an optional Cookie Login helper (`CookieLoginActivity` / `CookieManagerDialog`).

---

## Installation

### Option 1: Direct APK Download (Recommended)
1. Open **https://kunalyadawkunalyadaw42-debug.github.io/Mydownloader/website/** on your Android 8.0+ phone.
2. Tap **Download APK (4.65 MB)** to save `MyDownloader.apk`.
3. Open `MyDownloader.apk` from your browser notification or Downloads folder.
4. When prompted, allow **Install from Unknown Sources** for your browser or file manager, then tap **Install**.

### Option 2: Install via ADB
```bash
adb install release_outputs/MyDownloader-v1.2-release.apk
```
*(If upgrading from a differently signed debug build, run `adb uninstall com.mydownloader.browser` first.)*

---

## Build From Source

### Prerequisites
- JDK 11+ (or Android Studio bundled JBR)
- Android SDK (`compileSdk 37`, `minSdk 26`)

### Gradle Commands
Run unit tests:
```bash
./gradlew testDebugUnitTest --no-daemon
```

Build a debug APK:
```bash
./gradlew assembleDebug --no-daemon
```

Build a release APK (outputs unsigned APK when `keystore/my_downloader_release.jks` is absent, for reproducible/F-Droid builds):
```bash
./gradlew assembleRelease --no-daemon
```

On Windows PowerShell, use `.\gradlew.bat` in place of `./gradlew`.

---

## Tech Stack

| Layer | Technologies |
| :--- | :--- |
| **Language** | Kotlin, Java 11 bytecode target + core library desugaring (`desugar_jdk_libs_nio:2.1.4`) |
| **Build System** | Gradle `9.6.0`, Android Gradle Plugin `9.5.3`, R8 (`isMinifyEnabled = true`) |
| **UI** | AndroidX Views, ViewBinding, Material Components (`1.14.0`), `AppCompat`, `ConstraintLayout`, `RecyclerView`, `DocumentFile` (SAF) |
| **Networking & Media** | `OkHttp` (`4.12.0`), `NewPipeExtractor` (`v0.27.1`), `TAndroidLame` (`1.1` native `libmp3lame.so`), Android `MediaCodec` & `MediaMuxer` |
| **Concurrency & Serialization** | `kotlinx-coroutines-android` (`1.8.1`), `lifecycle-runtime-ktx` (`2.8.7`), `Gson` (`2.10.1`) |
| **Testing** | `JUnit` (`4.13.2`), AndroidX Test (`1.3.0`), Espresso (`3.7.0`) |

---

## Repository Structure

```text
├── app/                     # Android application module (Kotlin + XML Views)
├── fastlane/metadata/       # F-Droid / Fastlane store metadata (en-US, 512x512 icon, changelogs)
├── gradle/                  # Gradle wrapper and libs.versions.toml
├── website/                 # GitHub Pages mobile download landing page & APK
├── LICENSE                  # GNU General Public License v3.0
├── build.gradle.kts         # Root Gradle build configuration
└── settings.gradle.kts      # Project module configuration
```

---

## Contributing

Contributions, bug reports, and pull requests are welcome:
1. Fork this repository and create a topic branch from `main` (e.g., `git checkout -b fix/search-filter`).
2. Keep changes focused and add or update unit tests in [ExampleUnitTest.kt](app/src/test/java/com/example/mydownloader/ExampleUnitTest.kt).
3. Verify locally before opening a PR:
   ```bash
   ./gradlew testDebugUnitTest assembleDebug --no-daemon
   ```
4. Never commit keystores (`keystore/`, `*.jks`), `local.properties`, or IDE files.

---

## License

This project is licensed under the **GNU General Public License v3.0 or later (GPL-3.0-or-later)**. See [LICENSE](LICENSE) for the full license text.
