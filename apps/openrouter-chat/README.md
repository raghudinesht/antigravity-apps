# OpenChat (OpenRouter)

A minimal, Claude-inspired, local-first Android chat app (`com.raghudinesht.openchat`) powered by **OpenRouter**.

## Privacy & Offline-First Design

- **100% local except OpenRouter API calls:** No analytics, no telemetry, no accounts, no cloud sync, no third-party SDKs.
- **Encrypted API key storage:** Your OpenRouter API key is encrypted with **Android Keystore (AES-256-GCM)** and stored only in app-private storage (`MODE_PRIVATE`).
- **Backups disabled:** `android:allowBackup="false"`, `fullBackupContent="false"`, and strict `data_extraction_rules.xml` keep your API key and chat database off cloud backups and device transfers.
- **HTTPS only:** `usesCleartextTraffic="false"` and `network_security_config.xml` block all unencrypted HTTP traffic.

## Features (v1.0.0)

- **Warm Editorial UI:** Claude-inspired dark charcoal & terracotta theme with serif headings, comfortable typography, smooth pill composer, and IME keyboard handling.
- **Live Streaming Responses (SSE):** Instant token streaming with animated thinking dots, smart auto-scroll, and one-tap **Stop** button.
- **Rich Markdown Rendering:** Headings, bold/italic/strikethrough, inline code pills, bullet & numbered lists, blockquotes, links, dividers, and horizontally scrollable **code cards with one-tap Copy**.
- **Local Chat History (SQLite):** Slide-out drawer grouped by **Today / Yesterday / Previous 7 days / Older**, offline full-text search, **New chat**, **Rename**, and **Delete**.
- **Model Switcher:** Curated defaults + one-tap **Refresh live list** from OpenRouter (`GET /api/v1/models`, cached locally for offline browsing), search, **Free only** filter, and custom `provider/model` ID entry.
- **API Key Diagnostics:** Save, show/hide, **Test key** (`GET /api/v1/key`), and remove key directly in **Settings**.
- **Message Actions:** Copy response, regenerate last reply, long-press user message to copy, optional local system prompt.

*Planned for later:* live voice mode and image attachments.

## Download APK

Pre-built APKs are published under [GitHub Releases](https://github.com/raghudinesht/antigravity-apps/releases) with tag `openrouter-chat-v<version>`.

## Build from Source

Requires JDK 17+ and the Android SDK (`ANDROID_HOME`, platform `android-35`, build-tools `35.0.0`):

```bash
chmod +x build-apk.sh
./build-apk.sh
```

The signed APK is output to `build/openrouter-chat-v1.0.0.apk`.
