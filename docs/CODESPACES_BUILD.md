# HAALA WALLET — Codespaces build guide

## Requirements

- JDK 17
- Android SDK Command-line Tools
- API 36 platform and build-tools 36.0.0
- Android Gradle Plugin dependencies already declared by the repository

## Install SDK in Codespaces

```bash
export ANDROID_SDK_ROOT="$HOME/android-sdk"
export ANDROID_HOME="$ANDROID_SDK_ROOT"
mkdir -p "$ANDROID_SDK_ROOT/cmdline-tools"
cd /tmp
curl -LO https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
unzip -q commandlinetools-linux-11076708_latest.zip
mv cmdline-tools "$ANDROID_SDK_ROOT/cmdline-tools/latest"
export PATH="$ANDROID_SDK_ROOT/cmdline-tools/latest/bin:$ANDROID_SDK_ROOT/platform-tools:$PATH"
yes | sdkmanager --licenses
sdkmanager "platforms;android-36" "build-tools;36.0.0" "platform-tools"
```

Create `local.properties` locally (it is ignored by Git):

```properties
sdk.dir=/home/codespace/android-sdk
```

The `/home/codespace/android-sdk` path may differ; use `$HOME/android-sdk` with the exact expanded path.

## Build and test

```bash
./gradlew clean testDebugUnitTest lintDebug assembleDebug
./gradlew assembleRelease
```

Release signing is intentionally not invented. Configure an existing repository-approved keystore through environment variables or `signingConfigs` only when credentials are available:

```bash
./gradlew assembleRelease
```

## Verify output

```bash
ls -lh app/build/outputs/apk/debug/app-debug.apk app/build/outputs/apk/release/app-release.apk 2>/dev/null
apkanalyzer manifest application-id app/build/outputs/apk/release/app-release.apk
apkanalyzer manifest version-name app/build/outputs/apk/release/app-release.apk
```

Install on a connected API 26+ Android device:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
