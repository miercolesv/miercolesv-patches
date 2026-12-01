package app.pitchmod.patches.spotify

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.util.returnEarly
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private fun Instruction.string() = ((this as? ReferenceInstruction)?.reference as? StringReference)?.string
private fun Instruction.methodRef() = (this as? ReferenceInstruction)?.reference as? MethodReference

private fun requireClasses(vararg types: String) {
    val missing = types.filter { classDefByOrNull(it) == null }
    if (missing.isNotEmpty()) throw PatchException(
        "Spotify classes not found: ${missing.joinToString()}. Only Spotify 9.2.2.2593 is supported.", null
    )
}

// region native: liborbit loads libpmshim.so, whose pmsym wraps dlsym (AAudio callback, speed hooks)

private const val LIB_DIR = "lib/arm64-v8a"

internal val nativeShimPatch = patch {
    execute {
        val orbit = resourceFile("$LIB_DIR/liborbit-jni-spotify.so")
        if (!orbit.exists()) throw PatchException("$LIB_DIR/liborbit-jni-spotify.so not found (arm64 APK needed)", null)
        orbit.writeBytes(ElfHook.hook(orbit.readBytes()))

        // libpmshim.so: speed and vocals. ONNX Runtime: stem separation (loaded by the extension).
        for (lib in listOf("libpmshim.so", "libonnxruntime.so", "libonnxruntime4j_jni.so")) {
            val out = resourceFile("$LIB_DIR/$lib", copy = false)
            out.parentFile.mkdirs()
            val bundled = ElfHook::class.java.getResourceAsStream("/pitchmod/arm64-v8a/$lib")
                ?: throw PatchException("$lib missing from the patches file", null)
            bundled.use { input -> out.outputStream().use { input.copyTo(it) } }
        }
    }
}

// endregion

// region player state: every PlayerState -> PitchModRate.onState (speed and vocals of the audible song)

internal val playerStatePatch = patch {
    execute {
        PlayerStateConstructorFingerprint.method.apply {
            // Replace each return-void (keeps branch labels on it) by the hook, then return.
            instructions.withIndex().filter { it.value.opcode == Opcode.RETURN_VOID }.map { it.index }
                .reversed().forEach { i ->
                    replaceInstruction(i, "invoke-static/range {p0 .. p0}, $EXTENSION->onState(Ljava/lang/Object;)V")
                    addInstruction(i + 1, "return-void")
                }
        }
        MainActivityOnResumeFingerprint.method.addInstruction(
            0, "invoke-static/range {p0 .. p0}, $EXTENSION->onActivity(Landroid/app/Activity;)V"
        )
    }
}

// endregion

// region remote config: force the two android-zephyr flags of "Change song speed" on

internal val zephyrFlagsPatch = patch {
    execute {
        val insns = ZephyrConfigModelsFingerprint.method.instructions
        for (flag in listOf("enabled", "track_context_menu_enabled")) {
            val at = insns.indexOfFirst { it.opcode == Opcode.CONST_STRING && it.string() == flag }
            val getter = insns.drop(at + 1).firstOrNull { it.opcode == Opcode.INVOKE_VIRTUAL }?.methodRef()
            if (at < 0 || getter == null || getter.returnType != "Z" || getter.parameterTypes.isNotEmpty())
                throw PatchException("android-zephyr getter for \"$flag\" not found", null)
            mutableClassDefBy(getter.definingClass).methods
                .first { it.name == getter.name && it.parameterTypes.isEmpty() && it.returnType == "Z" }
                .returnEarly(true)
        }
    }
}

// endregion

// region song menu: "Change song speed" on every song, opening the extension's speed sheet

internal val songMenuPatch = patch {
    execute {
        requireClasses("Lp/icn;", "Lp/hcn;", "Lp/acn;", "Lp/fcn;", "Lp/w6j1;", "Lp/n5z;", "Lp/gf50;")
        TrackMenuFingerprint.method.apply {
            val insns = instructions
            val s = insns.indexOfFirst { it.string() == "track_playback_speed_control" }
            fun isAdd(i: Int) = insns[i].opcode == Opcode.INVOKE_VIRTUAL && insns[i].methodRef()?.let {
                it.name == "add" && it.parameterTypes == listOf("Ljava/lang/Object;")
            } == true
            // The stock item is one block between the previous item's list.add and its own.
            val start = (s downTo 0).first { isAdd(it) } + 1
            val end = (s until insns.size).first { isAdd(it) } + 1
            val list = (insns[end - 1] as FiveRegisterInstruction).registerC
            val listType = insns[end - 1].methodRef()!!.definingClass
            val titleRes = (start until end).map { insns[it] }
                .filterIsInstance<NarrowLiteralInstruction>().map { it.narrowLiteral }
                .firstOrNull { it ushr 24 == 0x7f } ?: throw PatchException("menu title resource not found", null)

            // New item first; the stock block (gated to editable playlists) becomes unreachable.
            // Registers clobbered are those the stock block clobbers (v2, v5, v9, v12-v15, v30-v39).
            val code = """
                invoke-virtual/range {p3 .. p3}, Lspotify/collection/esperanto/proto/CollectionTrack;->s()Lcom/spotify/cosmos/util/proto/TrackMetadata;
                move-result-object v5
                invoke-virtual {v5}, Lcom/spotify/cosmos/util/proto/TrackMetadata;->getLink()Ljava/lang/String;
                move-result-object v2
                invoke-virtual {v5}, Lcom/spotify/cosmos/util/proto/TrackMetadata;->getName()Ljava/lang/String;
                move-result-object v5
                invoke-static {v2, v5}, $EXTENSION->menuFor(Ljava/lang/String;Ljava/lang/String;)Lp/gf50;
                move-result-object v14
                if-eqz v14, :pitchmod_end
                new-instance v30, Lp/icn;
                sget-object v32, Lp/n5z;->c:Lp/n5z;
                const v9, $titleRes
                invoke-static {v9}, Ljava/lang/Integer;->valueOf(I)Ljava/lang/Integer;
                move-result-object v34
                new-instance v9, Lp/hcn;
                new-instance v12, Lp/acn;
                const/4 v13, 0x2
                invoke-direct {v12, v13}, Lp/acn;-><init>(I)V
                new-instance v13, Lp/fcn;
                sget-object v15, Lp/w6j1;->Y0:Lp/w6j1;
                sget-object v2, Lp/w6j1;->Z0:Lp/w6j1;
                invoke-direct {v13, v15, v2}, Lp/fcn;-><init>(Lp/gf50;Lp/gf50;)V
                invoke-direct {v9, v12, v13, v14}, Lp/hcn;-><init>(Lp/u6s1;Lp/fcn;Lp/gf50;)V
                const/16 v39, 0xf4
                const-string v31, "track_playback_speed_control"
                const/16 v33, 0x0
                const/16 v35, 0x0
                const/16 v36, 0x0
                const/16 v37, 0x0
                move-object/from16 v38, v9
                invoke-direct/range {v30 .. v39}, Lp/icn;-><init>(Ljava/lang/String;Lp/b7z;Lp/ecn;Ljava/lang/Integer;Ljava/lang/String;ZLp/trb1;Lp/hcn;I)V
                move-object/from16 v2, v30
                invoke-virtual {v$list, v2}, $listType->add(Ljava/lang/Object;)Z
                goto :pitchmod_end
            """.trimIndent().lines()
            // Branches into the stock block target its first instruction: replace that one
            // (it keeps the labels) and add the rest after it.
            val endInsn = insns[end]
            replaceInstruction(start, code.first())
            addInstructionsWithLabels(start + 1, code.drop(1).joinToString("\n"), ExternalLabel("pitchmod_end", endInsn))
        }
    }
}

// endregion

// region Settings > Playback: "Song speed" row after Crossfade

internal val settingsRowPatch = patch {
    execute {
        requireClasses("Lp/qq91;", "Lp/vne1;", "Lp/fsp;", "Lp/b6q0;", "Lp/x5q0;", "Lp/u5q0;")
        SettingsCatalogFingerprint.method.apply {
            val insns = instructions
            val s = insns.indexOfFirst { it.string() == "crossfade" }
            // The section's rows go into an Object[] passed to a static list factory.
            val j = (s until insns.size).first {
                insns[it].opcode == Opcode.INVOKE_STATIC &&
                    insns[it].methodRef()?.parameterTypes == listOf("[Ljava/lang/Object;")
            }
            val call = insns[j] as FiveRegisterInstruction
            val ref = insns[j].methodRef()!!
            val r = call.registerC
            val stock = "invoke-static {v$r}, ${ref.definingClass}->${ref.name}([Ljava/lang/Object;)${ref.returnType}"
            replaceInstruction(j, "invoke-static {v$r}, $EXTENSION->settingsRows([Lp/qq91;)[Lp/qq91;")
            addInstructions(j + 1, "move-result-object v$r\n$stock")
        }
    }
}

// endregion

@Suppress("unused")
val pitchModPatch = patch(
    name = "Vinyl speed and vocals",
    description = "Song speed changes pitch like a turntable. \"Change song speed\" on every song and " +
        "\"Song speed\" in Settings > Playback open a speed sheet with per-song and all-songs speeds, " +
        "and Vocals: remove (instrumental) or only vocals.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_SPOTIFY)
    extendWith("extensions/pitchmod.mpe")
    dependsOn(nativeShimPatch, playerStatePatch, zephyrFlagsPatch, songMenuPatch, settingsRowPatch)
}
