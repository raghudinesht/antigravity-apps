# Calculator

A lightweight, zero-dependency dark-mode Android Calculator app (`com.raghudinesht.calculator`) built with the Android SDK.

## Features

- **Standard Arithmetic:** Addition, subtraction, multiplication, division, decimals, smart `( )` parentheses balancing, and calculator-style percentages (`100 + 10% = 110`, `200 − 25% = 150`).
- **Live Preview:** Results update smoothly as you type, before pressing `=`.
- **Scientific Mode (`SCI`):** Collapsible panel with `sin`, `cos`, `tan`, `ln`, `log`, `√`, `^`, `π`, `e`, and `n!` (with **DEG / RAD** toggle).
- **Persistent History:** Recent calculations (up to 50) are saved locally; tap any entry to reuse its result, or clear history anytime.
- **Ergonomic Touches:** Tactile haptic feedback, ripple buttons, long-press backspace to clear all, long-press display/result to copy to clipboard, and orientation state persistence.
- **Tiny Footprint:** Zero external libraries; compiles in seconds using only the Android SDK (`minSdk 26`, `targetSdk 35`).

## Download APK

Pre-built APKs are stored in [GitHub Releases](https://github.com/raghudinesht/antigravity-apps/releases).

## Build from Source

Requires JDK 17+ and the Android SDK (`ANDROID_HOME`, platform `android-35`, build-tools `35.0.0`):

```bash
chmod +x build-apk.sh
./build-apk.sh
```

The script automatically runs the `ExpressionEvaluator` unit tests, compiles and links resources with `aapt2`, compiles Java sources, runs `d8`, aligns with `zipalign`, signs with `apksigner`, and outputs `build/calculator-v1.0.0.apk`.

To sign with your own keystore, set `KEYSTORE_PATH`, `KEYSTORE_PASS`, `KEY_ALIAS`, and `KEY_PASS`.
