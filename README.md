# Myra — Android AI Assistant

Myra is a native Android assistant built with **Kotlin** and **Jetpack Compose**. The project combines Gemini-powered responses with on-device conversation/learning components, voice interaction, accessibility-based screen actions, and Android app controls.

> **Competition status:** ChatGPT Round 1 — COMPLETE.

## Project at a glance

- **Platform:** Android
- **Language:** Kotlin
- **UI:** Jetpack Compose / Material 3
- **Build system:** Gradle (Kotlin DSL)
- **JDK:** 21
- **Minimum Android version:** Android 7.0 (API 24)
- **Compile / target SDK:** 36
- **Gemini integration:** Google Generative Language API
- **Application ID:** `com.aistudio.myra.assistant`

## Repository layout

The existing Android source tree is intentionally kept in the standard Gradle/Android layout. Do not move Kotlin files out of their packages or remove the Gradle wrapper when importing this repository into another development environment.

```text
Myraa1/
├── .github/
│   └── workflows/
│       └── build-apk.yml       # GitHub Actions debug APK build
├── app/
│   ├── build.gradle.kts        # Android app configuration/dependencies
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml
│       │   ├── assets/         # Bundled app data
│       │   ├── java/com/example/
│       │   │   ├── accessibility/
│       │   │   ├── brain/
│       │   │   ├── models/
│       │   │   ├── platform/
│       │   │   ├── services/
│       │   │   ├── ui/
│       │   │   ├── viewmodels/
│       │   │   └── voice/
│       │   └── res/            # Android resources and icons
│       └── test/               # JVM unit tests
├── gradle/
│   ├── libs.versions.toml      # Central dependency/plugin versions
│   └── wrapper/                # Gradle wrapper files
├── build.gradle.kts
├── gradle.properties
├── gradlew
├── gradlew.bat
├── metadata.json               # AI Studio project metadata
├── settings.gradle.kts
└── README.md
```

## Main code areas

| Folder | Responsibility |
|---|---|
| `brain/` | Intent understanding, conversation context, command planning and local learning logic |
| `accessibility/` | Accessibility tree reading and screen-control helpers |
| `platform/` | Android platform integrations, app launching and permission handling |
| `services/` | Gemini API integration and Android background/accessibility services |
| `ui/` | Compose screens, dialogs, settings and theme |
| `viewmodels/` | UI state and assistant orchestration |
| `voice/` | Speech input and text-to-speech components |
| `models/` | Shared app data models |
| `app/src/test/` | Unit tests |

## Build locally

Requirements: Android SDK with API 36 available and JDK 21.

### Windows

```powershell
gradlew.bat testDebugUnitTest
gradlew.bat assembleDebug
```

### Linux / macOS / Termux with a compatible Android SDK setup

```bash
chmod +x gradlew
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

The debug APK is generated at:

```text
app/build/outputs/apk/debug/app-debug.apk
```

## Gemini API key

Myra allows the user to enter and validate their Gemini API key from the app's **Settings** screen. The repository does not need a personal API key to be committed.

- Get/manage a key from [Google AI Studio](https://aistudio.google.com/app/apikey).
- Enter the key in Myra's Settings screen.
- Never commit API keys, signing credentials, local configuration files, or private keystores to GitHub or AI Studio.
- If a key was accidentally committed, revoke it and replace it; deleting it from the latest file alone does not remove it from Git history.

## Import this complete repository into Google AI Studio

1. Open [Google AI Studio](https://aistudio.google.com/) and enter **Build** mode.
2. In the prompt area's **Add files (+)** menu, choose **Import from GitHub**.
3. Select `mpmanojparmar700078-lab/Myraa1` and import the repository.
4. Keep the repository root as the project root. The root Gradle files, `gradlew`, `gradle/`, `app/`, and `metadata.json` are all part of the project.
5. Ask the AI Studio agent to inspect the existing Kotlin Android project before editing. Tell it to preserve the Gradle structure, package paths, app ID, existing tests, and signing setup.
6. After changes, review the file diff and sync/push the intended changes to GitHub. Pull external GitHub changes into AI Studio before continuing if the repository has moved ahead.

**Important:** Importing this repository makes its tracked source files available to AI Studio; it does not mean an APK has been built or installed. AI Studio may need to process the existing project and its dependencies. Verify the Gradle build and tests after any generated edits. Avoid creating a separate replacement project or copying only selected Kotlin files.

Official guide: [Build apps in Google AI Studio](https://ai.google.dev/gemini-api/docs/aistudio-build-mode).

## Continuous integration

GitHub Actions uses `.github/workflows/build-apk.yml` to build a debug APK on pushes and pull requests targeting `main` or `master`, and on manual workflow dispatch. The workflow uploads the generated debug APK as an Actions artifact.

A successful debug build is not the same as a signed release build or Play Store approval. Release signing credentials must remain private and must not be replaced casually.

## Working safely with the competition branches

- Keep each participant's work on a clearly named branch or pull request.
- Review diffs before merging; do not overwrite another participant's newer work.
- Preserve the existing Android package structure, application ID, tests, Gradle wrapper and app resources.
- Only submit the latest reviewed/fixed version as the completed update.
- Record round status and meaningful changes in commit messages or pull-request descriptions.

## Current verification notes

This README documents the repository layout and workflow. It does **not** certify that the latest source currently passes a build, that a release APK is signed, or that the app has Play Store approval. Check the latest GitHub Actions run and test results for the current verification status.
