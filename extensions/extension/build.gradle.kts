extension {
    name = "extensions/pitchmod.mpe"
}

android {
    namespace = "app.pitchmod.extension"
    // Spotify and ONNX Runtime both need API 24.
    defaultConfig { minSdk = 24 }
}

dependencies {
    // Spotify's obfuscated classes, resolved at runtime from the app; never bundled.
    compileOnly(project(":stub"))
    // ONNX Runtime Java API for stem separation; its native libraries are added to the APK
    // by the patch (see patches/build.gradle.kts), the extension only carries the classes.
    implementation(libs.onnxruntime.android)
}
