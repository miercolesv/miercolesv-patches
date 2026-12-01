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
import app.morphe.patcher.extensions.InstructionExtensions.removeInstruction
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import java.util.logging.Level
import java.util.logging.Logger

private fun Instruction.string() = ((this as? ReferenceInstruction)?.reference as? StringReference)?.string
private fun Instruction.methodRef() = (this as? ReferenceInstruction)?.reference as? MethodReference

private fun Instruction.typeRef() = ((this as? ReferenceInstruction)?.reference as? TypeReference)?.type
private fun MethodReference.descriptor() = "$definingClass->$name(${parameterTypes.joinToString("")})$returnType"

private val log = Logger.getLogger("pitchmod")

/** Names of obfuscated classes found by the patches, written into the extension (PitchModNames). */
internal val Names = linkedMapOf<String, String>()

private class Skip(message: String) : Exception(message)
private fun skip(message: String): Nothing = throw Skip(message)

/** Runs one optional feature; if this Spotify build does not have what it needs, it stays off. */
private inline fun failSafe(feature: String, block: () -> Unit) {
    try { block() } catch (e: Skip) { log.warning("$feature off: ${e.message}") }
    catch (e: Exception) { log.log(Level.WARNING, "$feature off", e) }
}

/** Registers an instruction reads and writes (wide pairs included). */
private class Regs(val reads: Set<Int>, val writes: Set<Int>)

private fun Instruction.regList(): List<Int> = when (this) {
    is FiveRegisterInstruction -> listOf(registerC, registerD, registerE, registerF, registerG).take(registerCount)
    is RegisterRangeInstruction -> (startRegister until startRegister + registerCount).toList()
    else -> listOfNotNull(
        (this as? OneRegisterInstruction)?.registerA,
        (this as? TwoRegisterInstruction)?.registerB,
        (this as? ThreeRegisterInstruction)?.registerC,
    )
}

private fun Instruction.regs(): Regs {
    val list = regList()
    if (this is FiveRegisterInstruction || this is RegisterRangeInstruction) return Regs(list.toSet(), emptySet())
    val wide = opcode.name.let { "wide" in it || "long" in it || "double" in it }  // smali names
    fun pair(r: Int) = if (wide) listOf(r, r + 1) else listOf(r)
    if (!opcode.setsRegister()) return Regs(list.flatMap(::pair).toSet(), emptySet())
    val a = list[0]
    val writes = if (opcode.setsWideRegister()) setOf(a, a + 1) else setOf(a)
    val reads = list.drop(1).flatMap(::pair).toMutableSet()
    if (opcode == Opcode.CHECK_CAST) reads += a
    return Regs(reads, writes)
}

private fun Instruction.isBranch() = this is OffsetInstruction || opcode.name.startsWith("return") || opcode == Opcode.THROW

/** Whether [reg] is read in [from, to) before being written, skipping [ignore]d indices. */
private fun readBeforeWrite(
    insns: List<Instruction>, from: Int, to: Int, reg: Int, ignore: Set<Int>, stopAtBranch: Boolean = false,
): Boolean {
    for (i in from until minOf(to, insns.size)) {
        if (i in ignore) continue
        val r = insns[i].regs()
        if (reg in r.reads) return true
        if (reg in r.writes) return false
        if (stopAtBranch && insns[i].isBranch()) return true
    }
    return false
}

// region native: liborbit loads libpmshim.so, whose pmsym wraps dlsym (AAudio callback, speed hooks)

private const val LIB_DIR = "lib/arm64-v8a"

internal val nativeShimPatch = patch {
    execute {
        val orbit = resourceFile("$LIB_DIR/liborbit-jni-spotify.so")
        if (!orbit.exists()) throw PatchException("$LIB_DIR/liborbit-jni-spotify.so not found (arm64 APK needed)", null)
        val orbitBytes = orbit.readBytes()
        // Speed hook slots of this build; without them speed still works through the
        // resampler, only speeds saved with Spotify's own playlist sheet would play twice.
        val hooks = SpeedHooks.find(orbitBytes)
        Logger.getLogger("pitchmod").info(hooks.message)
        if (hooks.entries == null) Logger.getLogger("pitchmod").warning("Native speed hooks off: ${hooks.message}")
        orbit.writeBytes(ElfHook.hook(orbitBytes))

        // libpmshim.so: speed and vocals.
        val out = resourceFile("$LIB_DIR/libpmshim.so", copy = false)
        out.parentFile.mkdirs()
        val bundled = ElfHook::class.java.getResourceAsStream("/pitchmod/arm64-v8a/libpmshim.so")
            ?: throw PatchException("libpmshim.so missing from the patches file", null)
        out.writeBytes(SpeedHooks.writeTable(bundled.use { it.readBytes() }, hooks.entries))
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
    execute { failSafe("Speed menu flags") {
        val insns = (ZephyrConfigModelsFingerprint.methodOrNull ?: skip("remote config not found")).instructions
        for (flag in listOf("enabled", "track_context_menu_enabled")) {
            val at = insns.indexOfFirst { it.opcode == Opcode.CONST_STRING && it.string() == flag }
            val getter = insns.drop(at + 1).firstOrNull { it.opcode == Opcode.INVOKE_VIRTUAL }?.methodRef()
            if (at < 0 || getter == null || getter.returnType != "Z" || getter.parameterTypes.isNotEmpty())
                skip("getter for \"$flag\" not found")
            mutableClassDefBy(getter.definingClass).methods
                .first { it.name == getter.name && it.parameterTypes.isEmpty() && it.returnType == "Z" }
                .returnEarly(true)
        }
    } }
}

// endregion

// region song menu: "Change song speed" on every song, opening the extension's speed sheet

/**
 * The stock item is one block between the previous item's list.add and its own: a gate
 * (editable playlist with a speed set) and then the item's construction, whose click callback
 * is a lambda object passed last to the item's action holder. The gate's first instruction
 * becomes a jump to the construction, and the lambda becomes the extension's callback.
 * Everything else, title, icon and item type, stays Spotify's own code.
 */
internal val songMenuPatch = patch {
    execute {
        failSafe("Song menu item") {
            val method = TrackMenuFingerprint.methodOrNull ?: skip("track menu not found")
            val insns = method.instructions
            val s = insns.indexOfFirst { it.string() == "track_playback_speed_control" }
            fun isAdd(i: Int) = insns[i].opcode == Opcode.INVOKE_VIRTUAL && insns[i].methodRef()?.let {
                it.name == "add" && it.parameterTypes == listOf("Ljava/lang/Object;")
            } == true
            val start = ((s downTo 0).firstOrNull { isAdd(it) } ?: skip("previous item not found")) + 1
            val end = ((s until insns.size).firstOrNull { isAdd(it) } ?: skip("list.add not found")) + 1
            fun isInit(i: Int) = insns[i].opcode.let { it == Opcode.INVOKE_DIRECT || it == Opcode.INVOKE_DIRECT_RANGE } &&
                insns[i].methodRef()?.name == "<init>"
            fun newInstanceOf(i: Int, type: String?, reg: Int) = insns[i].opcode == Opcode.NEW_INSTANCE &&
                (insns[i] as OneRegisterInstruction).registerA == reg && (type == null || insns[i].typeRef() == type)

            // The item: its constructor and new-instance.
            val itemInit = (s until end).firstOrNull { isInit(it) } ?: skip("item constructor not found")
            val itemType = insns[itemInit].methodRef()!!.definingClass
            val a = (itemInit downTo start).firstOrNull { newInstanceOf(it, itemType, insns[itemInit].regList()[0]) }
                ?: skip("item new-instance not found")
            if (a == start) skip("no gate before the item")

            // The click callback: last argument of a constructor whose last parameter is an
            // interface, built right there with new-instance T + T.<init>.
            class Callback(val holder: Int, val newT: Int, val tInit: Int, val type: String)
            val cb = (itemInit - 1 downTo a + 1).filter { isInit(it) }.firstNotNullOfOrNull { h ->
                val ref = insns[h].methodRef()!!
                val fn = ref.parameterTypes.lastOrNull()?.toString() ?: return@firstNotNullOfOrNull null
                val def = classDefByOrNull(fn) ?: return@firstNotNullOfOrNull null
                if (def.accessFlags and AccessFlags.INTERFACE.value == 0) return@firstNotNullOfOrNull null
                val r = insns[h].regList().last()
                val w = (h - 1 downTo a + 1).firstOrNull { r in insns[it].regs().writes } ?: return@firstNotNullOfOrNull null
                if (!newInstanceOf(w, null, r)) return@firstNotNullOfOrNull null
                val t = insns[w].typeRef()
                val ti = (w + 1 until h).firstOrNull {
                    isInit(it) && insns[it].methodRef()!!.definingClass == t && insns[it].regList()[0] == r
                } ?: return@firstNotNullOfOrNull null
                Callback(h, w, ti, fn)
            } ?: skip("click callback not found")

            // Instructions between new-instance T and T.<init> that only build T's arguments go too.
            val removed = sortedSetOf(cb.tInit)
            for (i in cb.tInit - 1 downTo cb.newT + 1) {
                val w = insns[i].regs().writes
                val pure = insns[i].opcode.name.startsWith("move") || insns[i].opcode.name.startsWith("const") ||
                    insns[i].opcode == Opcode.SGET_OBJECT || insns[i].opcode == Opcode.NEW_INSTANCE
                if (pure && w.isNotEmpty() && w.none { readBeforeWrite(insns, i + 1, end, it, removed) }) removed += i
            }
            // The construction must be straight-line code that needs nothing the gate computed.
            if ((a until end).any { insns[it].isBranch() }) skip("item construction has branches")
            val gateWrites = (start until a).flatMap { insns[it].regs().writes }.toSet()
            val kept = (a until end).filter { it !in removed && it != cb.newT }
            fun touched(r: Int) = kept.any { r in insns[it].regs().reads || r in insns[it].regs().writes }
            val needed = gateWrites.filter { readBeforeWrite(insns, a, end, it, removed + cb.newT) }
            if (needed.isNotEmpty()) skip("item construction uses registers set by the gate: $needed")
            fun deadAfter(r: Int) = !readBeforeWrite(insns, end, insns.size, r, emptySet(), stopAtBranch = true)
            val temps = gateWrites.filter { it < 16 }.sortedByDescending { deadAfter(it) }
            val x = temps.firstOrNull { !touched(it) } ?: skip("no free register")
            val y = temps.firstOrNull { it != x && !readBeforeWrite(insns, a, end, it, removed + cb.newT) }
                ?: skip("no free register")

            val track = "Lspotify/collection/esperanto/proto/CollectionTrack;"
            val meta = "Lcom/spotify/cosmos/util/proto/TrackMetadata;"
            val metaGetter = classDefByOrNull(track)?.methods?.firstOrNull {
                it.parameterTypes.isEmpty() && it.returnType == meta && it.accessFlags and AccessFlags.STATIC.value == 0
            } ?: skip("CollectionTrack metadata getter not found")
            val trackReg = "p" + ((if (method.accessFlags and AccessFlags.STATIC.value != 0) 0 else 1) +
                method.parameterTypes.take(2).map { if (it.toString() == "J" || it.toString() == "D") 2 else 1 }.sum())

            // Edits: prologue on the gate's first instruction (keeps its labels), then the callback.
            val itemInsn = insns[a]
            val endInsn = insns[end]
            val newTInsn = insns[cb.newT]
            val removedInsns = removed.map { insns[it] }
            val code = """
                invoke-virtual/range {$trackReg .. $trackReg}, $track->${metaGetter.name}()$meta
                move-result-object v$x
                invoke-virtual {v$x}, $meta->getLink()Ljava/lang/String;
                move-result-object v$y
                invoke-virtual {v$x}, $meta->getName()Ljava/lang/String;
                move-result-object v$x
                invoke-static {v$y, v$x}, $EXTENSION->menuFor(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;
                move-result-object v$x
                if-eqz v$x, :pitchmod_end
                check-cast v$x, ${cb.type}
                goto :pitchmod_item
            """.trimIndent().lines()
            method.replaceInstruction(start, code.first())
            method.addInstructionsWithLabels(
                start + 1, code.drop(1).joinToString("\n"),
                ExternalLabel("pitchmod_end", endInsn), ExternalLabel("pitchmod_item", itemInsn),
            )
            for (insn in removedInsns.reversed()) method.removeInstruction(insns.indexOfFirst { it === insn })
            val r = (newTInsn as OneRegisterInstruction).registerA
            method.replaceInstruction(insns.indexOfFirst { it === newTInsn }, "move-object/from16 v$r, v$x")
            Names["menuFn"] = cb.type
            log.info("song menu: item ${itemType}, callback ${cb.type}, registers v$x v$y")
        }
    }
}

// endregion

// region Settings > Playback: "Song speed" row after Crossfade

/**
 * The row is built by the extension with the types of the Equalizer row (a row whose click
 * runs code instead of opening a page), passed to it by name. The Playback section's rows go
 * into an Object[] for a list factory: the extension gets that array first and adds its row.
 */
internal val settingsRowPatch = patch {
    execute {
        failSafe("Settings row") {
            val method = SettingsCatalogFingerprint.methodOrNull ?: skip("settings catalog not found")
            val insns = method.instructions
            fun initAt(i: Int) = insns[i].methodRef()?.takeIf {
                it.name == "<init>" && (insns[i].opcode == Opcode.INVOKE_DIRECT || insns[i].opcode == Opcode.INVOKE_DIRECT_RANGE)
            }
            val e = insns.indexOfFirst { it.string() == "equalizer" }
            if (e < 0) skip("Equalizer row not found")
            val row = (e until insns.size).firstOrNull { initAt(it)?.parameterTypes?.size == 13 } ?: skip("row constructor not found")
            val callbacks = (e downTo 0).firstOrNull {
                initAt(it)?.parameterTypes?.let { p -> p.size == 3 && p[0] == "Z" } == true
            } ?: skip("row callbacks not found")
            val action = (callbacks + 1 until row).firstOrNull { initAt(it)?.parameterTypes?.size == 2 } ?: skip("row action not found")
            val analytics = (action downTo 0).firstOrNull {
                initAt(it)?.parameterTypes?.map { p -> p.toString() } == listOf("I", "Z")
            } ?: skip("row analytics not found")

            val c = insns.indexOfFirst { it.string() == "crossfade" }
            val j = (c until insns.size).firstOrNull {
                insns[it].opcode == Opcode.INVOKE_STATIC && insns[it].methodRef()?.parameterTypes == listOf("[Ljava/lang/Object;")
            } ?: skip("Playback section list not found")
            val r = insns[j].regList()[0]
            val array = (j downTo c).firstOrNull { insns[it].opcode == Opcode.NEW_ARRAY && (insns[it] as OneRegisterInstruction).registerA == r }
                ?.let { insns[it].typeRef() } ?: "[Ljava/lang/Object;"
            if (r >= 16) skip("unexpected register v$r")

            val found = mapOf(
                "row" to initAt(row)!!.descriptor(),
                "rowAction" to initAt(action)!!.descriptor(),
                "rowAnalytics" to initAt(analytics)!!.descriptor(),
                "rowCallbacks" to initAt(callbacks)!!.descriptor(),
            )
            val ref = insns[j].methodRef()!!
            method.replaceInstruction(j, "invoke-static {v$r}, $EXTENSION->settingsRows([Ljava/lang/Object;)[Ljava/lang/Object;")
            method.addInstructions(j + 1, """
                move-result-object v$r
                check-cast v$r, $array
                invoke-static {v$r}, ${ref.definingClass}->${ref.name}([Ljava/lang/Object;)${ref.returnType}
            """.trimIndent())
            Names += found
            log.info("settings row: ${found["row"]}")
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

    // The extension is merged now: give it the names found by the patches above.
    execute {
        failSafe("kotlin.Unit") {
            Names["unit"] = (KotlinUnitFingerprint.originalClassDefOrNull ?: skip("not found")).type
        }
        val spec = Names.entries.joinToString("\\n") { "${it.key}=${it.value}" }
        Names.clear()
        val m = mutableClassDefBy("Lp/PitchModNames;").methods.first { it.name == "spec" }
        val i = m.instructions.indexOfFirst { it.opcode == Opcode.CONST_STRING }
        m.replaceInstruction(i, "const-string v${(m.instructions[i] as OneRegisterInstruction).registerA}, \"$spec\"")
    }
}
