group = "app.pitchmod"

patches {
    about {
        name = "miercolesv patches"
        description = "Patches for Android apps"
        source = "git@github.com:miercolesv/miercolesv-patches.git"
        author = "miercolesv"
        contact = "na"
        website = "na"
        license = "GPLv3"
    }
}

// Native libraries shipped inside the patches file and added to lib/arm64-v8a by the patch:
// libpmshim.so (shim/, built with shim/build.sh) and ONNX Runtime's two libraries from its Android AAR.
val onnxRuntimeAar: Configuration by configurations.creating { isTransitive = false }

dependencies {
    onnxRuntimeAar(variantOf(libs.onnxruntime.android) { artifactType("aar") })
}

tasks.processResources {
    from(rootProject.projectDir.resolve("shim/libpmshim.so")) {
        into("pitchmod/arm64-v8a")
    }
    from({ zipTree(onnxRuntimeAar.singleFile) }) {
        include("jni/arm64-v8a/*.so")
        eachFile { path = "pitchmod/arm64-v8a/$name" }
        includeEmptyDirs = false
    }
}

// patches-list.json for releases (README patch list): run by semantic-release before publish.
val patchListGeneratorClasspath: Configuration by configurations.creating

dependencies {
    compileOnly(libs.gson)
    patchListGeneratorClasspath(libs.gson)
}

tasks {
    register<JavaExec>("generatePatchesList") {
        description = "Writes patches-list.json"
        dependsOn(build)
        classpath = sourceSets["main"].runtimeClasspath + patchListGeneratorClasspath
        mainClass.set("util.PatchListGeneratorKt")
        argumentProviders.add(CommandLineArgumentProvider { listOf(jar.get().archiveFile.get().asFile.absolutePath) })
    }

    // Used by gradle-semantic-release-plugin.
    publish {
        dependsOn("generatePatchesList")
    }
}
