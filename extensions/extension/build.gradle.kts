extension {
    name = "extensions/pitchmod.mpe"
}

android {
    namespace = "app.pitchmod.extension"
}

dependencies {
    // Spotify's obfuscated classes, resolved at runtime from the app; never bundled.
    compileOnly(project(":stub"))
}
