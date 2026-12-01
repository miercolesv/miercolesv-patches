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

// Native libraries shipped inside the patches file and added to lib/arm64-v8a by the patch:
// libpmshim.so (shim/build.sh) and ONNX Runtime's two libraries from its Android AAR.
val onnxRuntimeAar: Configuration by configurations.creating { isTransitive = false }

dependencies {
    onnxRuntimeAar(variantOf(libs.onnxruntime.android) { artifactType("aar") })
}

tasks.processResources {
    from(rootProject.projectDir.resolve("../shim/libpmshim.so")) {
        into("pitchmod/arm64-v8a")
    }
    from({ zipTree(onnxRuntimeAar.singleFile) }) {
        include("jni/arm64-v8a/*.so")
        eachFile { path = "pitchmod/arm64-v8a/$name" }
        includeEmptyDirs = false
    }
}
