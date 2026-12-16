# Plan: Incorporate How-To Explainer Videos Across Android, Desktop, Docs, and Play Store

## User Prompts

1. `how to incorporate these videos in the widget?`
2. `Can you upload to youtube or do I have to do that?`
3. `/browser`
4. `I changed both listings to public. Proceed with incorporating these videos into the widget.`

---

## Published Video Links

- **16:9 Landscape (Play Store, Desktop, Tablets, Landscape Android):** `https://youtu.be/JQdu9zcy-W8`
- **9:16 Vertical (Portrait Android phones):** `https://youtube.com/shorts/lGNKJwYAStA`

---

## Architecture & Changes

1. **Shared (`:shared`)**
   - Add `shared/src/main/kotlin/com/weatherwidget/shared/util/HelpVideoLinks.kt` holding the canonical YouTube URLs, `overviewUrl(platform: Platform, isPortrait: Boolean = false)` (selects 9:16 on portrait Android, 16:9 on landscape Android and Desktop), and `Chapter` deep-link builder (`chapterUrl(chapter)`).
   - Add `SettingsSection.HOW_TO_USE("How to Use")` right before `FEEDBACK` for both `Platform.ANDROID` and `Platform.DESKTOP` so both Settings screens stay in strict lockstep.
2. **Android (`:app`)**
   - Add `how_to_use_title`, `how_to_use_description`, `watch_video_guide`, and `config_watch_video_guide` to `values/strings.xml` and all 20 shipped `values-*/strings.xml` locale files (preserving `LocaleResourceParityTest` parity). Reuse existing `support_development_no_browser` for the no-browser toast fallback.
   - Add the **How to Use** section (`android:tag="settings_section"`) in `activity_settings.xml` before Feedback & Bug Reports and wire `watch_video_guide_button` in `SettingsActivity.kt` to open `HelpVideoLinks.overviewUrl(Platform.ANDROID, isPortrait)` via `Intent.ACTION_VIEW`.
   - Add a non-blocking **Watch 2-min How-To Video** button (`config_watch_video_button`) below the location card in `activity_config.xml` / `ConfigActivity.kt` so first-time users can watch the walkthrough right from widget setup.
3. **Desktop (`:desktop`)**
   - Add `SettingsCard(title = SettingsSection.HOW_TO_USE.title)` before `FEEDBACK` in `SettingsWindow.kt` with a **Watch Video Guide** button (`testTag("watch_video_guide_btn")`) calling `openInBrowser(HelpVideoLinks.overviewUrl(Platform.DESKTOP))`.
4. **Docs & Play Store Metadata**
   - Add `fastlane/metadata/android/en-US/video.txt` with `https://youtu.be/JQdu9zcy-W8` (standard Fastlane `supply` preview video field).
   - Link both videos in `README.md` (Overview) and `video/README.md` (Published Videos).

---

## Verification Plan

- **New Unit / UI Tests:**
  - `shared/src/test/kotlin/com/weatherwidget/shared/util/HelpVideoLinksTest.kt` — URLs, platform/orientation routing, and chapter deep links.
  - `app/src/test/java/com/weatherwidget/ui/HelpVideoLinksRoboTest.kt` — launches `SettingsActivity` and `ConfigActivity` in portrait and landscape qualifiers, clicks the video buttons, and verifies the fired `ACTION_VIEW` Intent URI.
- **New Integration Tests:**
  - Cross-module Settings section parity (`SettingsSection` in `:shared` validated against Android inflated `activity_settings.xml` via `SettingsSectionOrderRoboTest` and Compose `SettingsWindow` via `SettingsWindowSectionsTest`).
- **Existing Tests Updated:**
  - `HardcodedUserFacingStringTest.kt` — add `"How to Use"` canonical `SettingsSection` title to the allowlist.
  - `SettingsWindowSectionsTest.kt` — assert `Watch Video Guide` button renders inside the `How to Use` card.
  - `LocaleResourceParityTest.kt` — runs unchanged to verify all 20 locales carry every new string key cleanly.
- **Runtime & End-of-Task Gate:**
  - `./scripts/staggered-tests.sh --install && ./scripts/buildStart-desktop.sh`
  - Visual screenshot verification of Settings and ConfigActivity on `Medium_Phone_API_36`.
