# OpenChat (OpenRouter)

A minimal, Claude-inspired, local-first Android chat app (`com.raghudinesht.openchat`) powered by **OpenRouter**.

## Privacy & Offline-First Design

- **100% local except OpenRouter API calls:** No analytics, no telemetry, no accounts, no cloud sync, no third-party SDKs.
- **Encrypted API key storage:** Your OpenRouter API key is encrypted with **Android Keystore (AES-256-GCM)** and stored only in app-private storage (`MODE_PRIVATE`).
- **Backups disabled:** `android:allowBackup="false"`, `fullBackupContent="false"`, and strict `data_extraction_rules.xml` keep your API key and chat database off cloud backups and device transfers.
- **HTTPS only:** `usesCleartextTraffic="false"` and `network_security_config.xml` block all unencrypted HTTP traffic.

## Features (v1.2.0)

- **Zero-Setup Defaults:** Starts ready on **`openrouter/free`** with **Medium reasoning** enabled—just paste your OpenRouter API key and start chatting.
- **Warm Editorial UI:** Claude-inspired dark charcoal & terracotta theme with serif headings, comfortable typography, 2-row floating pill composer, and smooth IME keyboard handling.
- **Silky 60fps Streaming (SSE):** Vsync-paced (`Choreographer`) token reveal + incremental Markdown block patching (zero view teardown flicker!), floating **Scroll to bottom** pill, animated thinking dots, and instant **Stop**.
- **Reasoning Mode (Extended Thinking):** Unified OpenRouter `reasoning: { effort }` selector (**Off / Low / Med / High**) right inside the composer and Settings, live parsing for `delta.reasoning`, `reasoning_content`, and `reasoning_details`, persisted in SQLite v2, and a Claude-style collapsible **`Thinking…` / `Thought for Xs`** card.
- **Gesture-Driven Sidebar Drawer:** Custom velocity-aware `SwipeDrawerLayout` — swipe right from anywhere to drag open, swipe left to drag close, or tap outside (smartly avoids horizontal code-card scrolls!). Grouped by **Today / Yesterday / Previous 7 days / Older** with relative timestamps, offline search, **New chat**, **Rename**, and **Delete**.
- **Rich Markdown Rendering:** Headings, bold/italic/strikethrough, inline code pills, bullet & numbered lists, blockquotes, links, dividers, and horizontally scrollable **code cards with one-tap Copy**.
- **Automatic Model Switcher:** Silently refreshes OpenRouter's live catalog in the background on app launch (if >6h stale) and when opening the picker (if >5m stale)—no manual refresh button. Instantly shows the cached list and smoothly cross-fades updated models when available. Includes search, persistent **Free only** filter, selected check indicator, and custom `provider/model` ID entry.
- **API Key Diagnostics:** Save, show/hide, **Test key** (`GET /api/v1/key`), and remove key directly in **Settings**.
- **Message Actions:** Copy response, regenerate last reply, inline **Retry** on error cards, long-press user message to **Copy** or **Edit & resend**, optional local system prompt.

*Planned for later:* live voice mode and image attachments.

## Download APK

Pre-built APKs are published under [GitHub Releases](https://github.com/raghudinesht/antigravity-apps/releases) with tag `openrouter-chat-v<version>`.

## Build from Source

Requires JDK 17+ and the Android SDK (`ANDROID_HOME`, platform `android-35`, build-tools `35.0.0`):

```bash
chmod +x build-apk.sh
./build-apk.sh
```

The signed APK is output to `build/openrouter-chat-v1.2.0.apk`.
