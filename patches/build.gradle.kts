group = "app.pitchmod"

patches {
    about {
        name = "Pitch mod patches"
        description = "Vinyl song speed and vocals for Spotify"
        source = "git@github.com:miercolesv/spotifiy-android-pitch.git"
        author = "miercolesv"
        contact = "na"
        website = "na"
        license = "GPLv3"
    }
}

// The native library (built with shim/build.sh) ships inside the patches file.
tasks.processResources {
    from(rootProject.projectDir.resolve("../shim/libpmshim.so")) {
        into("pitchmod/arm64-v8a")
    }
}
