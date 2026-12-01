package app.pitchmod.patches.spotify

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility

internal const val EXTENSION = "Lp/PitchModRate;"

/**
 * The extension and some patches reference Spotify's obfuscated classes (p/vne1, p/icn, ...)
 * and the native shim hooks fixed offsets in liborbit-jni-spotify.so, so only this exact
 * build is supported. Fingerprints locate code by content; each patch also checks the
 * classes it needs and fails with a clear message on another build.
 */
val COMPATIBILITY_SPOTIFY = Compatibility(
    name = "Spotify",
    packageName = "com.spotify.music",
    apkFileType = ApkFileType.APK,
    appIconColor = 0x1ED760,
    targets = listOf(AppTarget(version = "9.2.2.2593")),
)
