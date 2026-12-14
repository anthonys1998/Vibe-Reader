# Vibe Reader

Vibe Reader is an Android ebook library and reader. Books are imported into app-private storage, and the library, reading progress, notes, and settings are stored locally. No account or cloud sync is required for reading.

## Features

- Read EPUB, PDF, TXT, MOBI, AZW/AZW3, CBZ, and CBR books. DRM-protected books and KFX are not supported.
- Organize books in named libraries; search, sort, filter, and track reading progress.
- Use EPUB contents, bookmarks, highlights, notes, text search, text-to-speech, adjustable reading controls, and accessibility settings. PDF and comics support page navigation and zoom.
- Discover with a cover-forward Standard Ebooks shelf, Latest/Popular/Browse controls, title/author search, and tappable synopsis/genre details with covers. Switch every source between grid and list with a shared setting that persists across launches. Optional Project Gutenberg and custom OPDS/HTML catalogs use the same separate Add action.
- Choose whether a custom source's Add downloads an available EPUB or opens Website to EPUB. Configure HTML book-list selectors with editable Groq suggestions, same-site search/latest/popular URLs, and converter scraper settings saved per website. Cover thumbnails use bounded in-memory caches, and local book covers appear in library rows.
- Queue website-to-EPUB conversions, pause/resume/cancel them, and recover from interruptions using saved chapter checkpoints. Android may delay background work.
- Back up and restore books, reading data, settings, discovery sources, and conversion checkpoints. Export a book in its original format or share its original file. Including the Groq API key in a backup requires a password and encrypts the key.
- Generate note summaries with Groq, then edit and save them locally. Summary generation uses the network; saved summaries can be read and edited offline. Regenerating after manual edits requires confirmation.

## Customize the reader

Open a text book and double-tap the page to show the toolbar. If you enabled single taps or custom zones, tap the center instead.

- **Type → Color** offers 12 paper and ink combinations, custom hex colors, textures and E-Ink mode. The toolbar's day/night button recalls the last palette used for each brightness group.
- **Type → Type** adjusts the font, weight, italics, shadow, alignment, indentation, hyphenation and spacing. Automatic hyphenation depends on WebView language support.
- **Type → Page** adjusts side, top and bottom margins. Two-page landscape mode applies to reflowable text in Pages mode at widths of 600 CSS pixels or more.
- **Type → Saved** stores up to four appearance profiles. Profiles share your current imported font file. Reader controls and E-Ink mode are separate settings.
- **More → Reader settings → Reading** switches between Pages and Scroll. Set transition time to zero for instant turns.
- **Controls** maps eight tap zones and two vertical swipes to reader actions. The center always toggles the toolbar when zones are on. Vertical gestures in Scroll mode remain available for scrolling. Volume-key paging is optional.
- **Screen** controls brightness, the left-edge brightness gesture, screen wake, orientation, the status bar and individual footer fields. The reader restores the window settings when you leave.
- **Auto** adjusts read-aloud pitch and speed. Set seconds per screen for automatic page turns, or select smooth or line movement in Scroll mode. Touch the page to stop. Auto-read stops at chapter boundaries. Reduced motion and E-Ink use page steps.

PDF and comic readers share the screen brightness, screen wake, status bar, orientation and volume-key controls. Fixed-layout pages retain their original geometry.

## Build locally

Open this repository in Android Studio and allow Gradle to sync. The app version name is 2.0. CI continues to assign monotonically increasing version codes; local builds use the configured default. The project uses Kotlin, Jetpack Compose, Room, and Android WebView; it is configured for Android SDK 36, JDK 17, NDK 28.2.13676358, and CMake 3.22.1. There is no Gradle wrapper in the repository, so use Android Studio's configured Gradle installation or an installed Gradle 9.1.0.

To run the unit tests and build a debug APK with Gradle installed:

    gradle :app:testDebugUnitTest :app:assembleDebug

The debug APK is written to app/build/outputs/apk/debug/app-debug.apk. Local builds use the app's default version code unless you pass -PappVersionCode=NUMBER.

## Download an APK from GitHub Actions

Open the **Actions** tab, select **Build Android APK**, and choose a run on the `anthonys1998-Groq` branch. After the run finishes, download its artifact from the run's **Artifacts** section:

- **Paperlight-debug** is uploaded for pull requests, other branches, and trusted builds where signing credentials are not configured. It uses the runner's debug key, which may differ between runs.
- **Paperlight-release** is uploaded only when a trusted push or explicit release dispatch builds a signed APK and its package, version code, and signer checks pass.

The earlier run 45302865490 has no APK artifact: its workflow built and tested the debug APK but only uploaded a signed artifact, and signing credentials were unavailable. Runs using this updated workflow upload Paperlight-debug when a signed build is not produced.

Both variants use the same application ID, `com.paperlight.reader`. Android will not install an APK over an existing app if the signing keys differ. Before switching to a differently signed debug APK, export a backup from the app; replacing the installed app may require uninstalling it, which removes its private app data.

For a signed release, configure the four Android keystore secrets (`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, and `ANDROID_KEY_PASSWORD`) and `ANDROID_EXPECTED_CERT_SHA256`. Trusted pushes to `main` or `anthonys1998-Groq` can produce a release when those values are present. A manual signed-release request must be dispatched from one of those branches; it requires the same values and fails clearly when they are missing or invalid. The APK signer must match the configured expected fingerprint. Release version codes must be greater than 106 and greater than the version code of any installed APK you intend to update. The workflow does not pin the signer to the older run 66 debug artifact. Pull requests do not receive signing secrets.

GitHub Actions [run 45518939581](https://github.com/anthonys1998/Vibe-Reader/actions/runs/45518939581) on commit `36b675d` passed the unit-test/debug-assembly step and uploaded [Paperlight-debug artifact 14978033473](https://github.com/anthonys1998/Vibe-Reader/actions/runs/45518939581/artifacts/14978033473). This pass supersedes an earlier run that transiently hit Maven Central HTTP 429. Device behavior and live Groq checks remain pending; APK installation, signed-release production, and background scheduling have not been verified here.

## Data and privacy

- Imported books and reader data are kept in app-private storage. Uninstalling the app removes them; make a backup first if you need to keep them.
- Reading and library management work locally. Network access is used for Discover, requested website-to-EPUB conversion, and AI summary generation when configured.
- See the licenses and author notices in `app/src/main/cpp/libmobi` for the bundled libmobi source. Its encryption support is disabled in this build.
