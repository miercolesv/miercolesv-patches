# Pitch mod as Morphe patches

One patch, **Vinyl speed and vocals**, for Spotify **9.2.2.2593** (arm64): song speed changes
pitch like a turntable, "Change song speed" on every song, "Song speed" in Settings >
Playback, and Vocals (remove / only vocals). Same result as the `build.sh` APK (v14): the
patched code and both native libraries are identical.

## Install on the phone

1. Install Morphe Manager.
2. Download `patches-<version>.mpp` from this repository's Releases (the repository is
   private, so download it in a browser where you are logged in to GitHub) and import the
   file in Morphe Manager as a patches source.
3. To update over the app you already have installed, import your signing key first
   (`key.p12`, alias and password `pitchmod`, PKCS12) in the Manager's keystore setting.
   With the Manager's own key, Spotify must be uninstalled once (log in again after).
4. Patch the original Spotify 9.2.2.2593 APK (`apk/join.sh` in this repo, or APKMirror) and
   install.
   Use the **Standard** install. A root **Mount** install keeps the native libraries of the
   original app, so `libpmshim.so` is missing: the Settings row then reads "Song speed:
   inactive" and logcat shows `libpmshim not loaded`.

## Stem separation test (1.1.0, temporary)

Settings > Playback > "Stem separation test" times every `.onnx` model in
`Android/data/com.spotify.music/files/pitchmod/` with ONNX Runtime (CPU 4 threads, CPU all
cores, XNNPACK, NNAPI) and shows the real-time factor (processing / audio time; live needs
about 0.6 or less). Input is noise, so only the speed is measured. Example model:
htdemucs `htdemucs_fp16weights.onnx` (166 MB, MIT) from huggingface.co/StemSplitio/htdemucs-onnx:

```
adb push htdemucs_fp16weights.onnx /sdcard/Android/data/com.spotify.music/files/pitchmod/
```

## How it is built

- `patches/` — Kotlin patches. Code is found by content (strings, signatures, the shape of
  a method), not by obfuscated names:
  - `nativeShimPatch`: liborbit-jni-spotify.so loads libpmshim.so (`ElfHook.kt`, port of
    `patch_native.py`) and adds `../shim/libpmshim.so`, which the patches file carries.
  - `playerStatePatch`: every `AutoValue_PlayerState` -> `PitchModRate.onState`;
    `SpotifyMainActivity.onResume` -> `PitchModRate.onActivity`.
  - `zephyrFlagsPatch`: the two `android-zephyr` getters (found through `models()`) return true.
  - `songMenuPatch`: the track menu item, in place of the stock gated block.
  - `settingsRowPatch`: the "Song speed" row after Crossfade.
- `extensions/extension/` — the Java extension (`p.PitchModRate`, `p.PitchModMenu`),
  merged into the app. Normal Java: lambdas and extra classes are fine here.
- `stub/` — compile-only stubs of Spotify's obfuscated classes the extension calls; never
  bundled.
- `runner/` — patches an APK on a computer, as the Manager does, and signs it.

Only 9.2.2.2593 is supported: the extension and the menu item use obfuscated class names
(`p.vne1`, `p.icn`, ...) and the native shim hooks fixed offsets in liborbit. Each patch
checks the classes it needs and fails with a clear message on another build.

## Building

GitHub Actions (`.github/workflows/patches.yml`) builds on every push to `main` that touches
`morphe/` or `shim/libpmshim.so`, and publishes the `.mpp` as a release.

Locally, with a GitHub token that can read packages:

```
cd morphe
./gradlew :patches:buildAndroid -Pgpr.user=<github user> -Pgpr.key=<token>
```

Without GitHub Packages access, build Morphe's patcher and Gradle plugin from source:

```
git clone --depth 1 --branch v2.7.0 https://github.com/MorpheApp/morphe-patcher /tmp/mp
(cd /tmp/mp && ./gradlew jar generatePomFileForMorphe-patcher-publicationPublication &&
  mvn install:install-file -Dfile=build/libs/morphe-patcher-2.7.0.jar \
    -DpomFile=build/publications/morphe-patcher-publication/pom-default.xml)
git clone --depth 1 --branch v2.1.2 https://github.com/MorpheApp/morphe-patches-gradle-plugin /tmp/mgp
ANDROID_HOME=<sdk with platforms;android-36> ./gradlew -PmorphePluginSource=/tmp/mgp :patches:buildAndroid
```

Output: `patches/build/libs/patches-<version>.mpp`. Bump `version` in `gradle.properties`
for each release.

## Testing on a computer

```
./gradlew -PmorphePluginSource=/tmp/mgp :runner:installDist
runner/build/install/runner/bin/runner patches/build/libs/patches-1.0.0.mpp \
    ../apk/com.spotify.music_9.2.2.2593.apk /tmp/out.apk ../key.p12 [android-sdk]
```

With the SDK path, the patcher also checks the patched DEX with `dexdump`/`d8` and a
cross-DEX class check. That check reports 7 missing `com.google.wear` classes from stock
Spotify (Wear OS only, not ours), so run without it and check the new DEX files (the
patcher puts modified classes in a new `classesN.dex`) with d8 instead.
