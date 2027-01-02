# antigravity-apps

A collection of personal Android apps built with Antigravity.

## Repository Structure

Each app lives as a standalone project under `apps/<app-name>/`:

```
antigravity-apps/
├── README.md
├── .gitignore
└── apps/
    ├── calculator/        # Modern dark-mode Calculator (standard + scientific)
    └── openrouter-chat/   # Claude-inspired, local-first OpenRouter AI chat app
```

## Where APKs Are Stored

Built APKs are **not** committed to git history (to keep clones fast and small). Instead, every release APK is permanently stored under **[GitHub Releases](https://github.com/raghudinesht/antigravity-apps/releases)** with tags formatted as `<app-name>-v<version>` (for example, `calculator-v1.0.1`, `openrouter-chat-v1.0.0`).

Signing keystores (`*.jks`, `*.keystore`) are always gitignored and never committed.

## Apps

| App | Description | Source | Latest APK |
| --- | --- | --- | --- |
| **OpenChat** | Claude-inspired, offline-first OpenRouter chat (Android 13+) with encrypted local API key, smooth streaming, reasoning mode, flagship Voice Chat Mode (live orb + equalizer + zero-402 dual STT/TTS), swipeable SQLite history, and auto-updating model picker | [`apps/openrouter-chat/`](apps/openrouter-chat/) | [openrouter-chat-v1.5.0](https://github.com/raghudinesht/antigravity-apps/releases/tag/openrouter-chat-v1.5.0) |
| **Calculator** | Dark-mode calculator with live preview, smart parentheses, history, and optional scientific mode | [`apps/calculator/`](apps/calculator/) | [calculator-v1.0.1](https://github.com/raghudinesht/antigravity-apps/releases/tag/calculator-v1.0.1) |

## Building an App Locally

Requires Java 17+ (or 21) and the Android SDK (`ANDROID_HOME` set, platform `android-35`, build-tools `35.0.0`):

```bash
cd apps/calculator
./build-apk.sh
```

The signed APK will be output to `apps/calculator/build/calculator-v1.0.1.apk`.
