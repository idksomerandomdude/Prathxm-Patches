package app.prathxm.chess.patches.stockfish

import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.PatchException
import app.prathxm.chess.patches.misc.settings.settingsPatch
import app.prathxm.chess.patches.shared.Constants
import app.prathxm.chess.patches.shared.markFeaturePatched
import app.prathxm.chess.patches.shared.returnString
import com.android.tools.smali.dexlib2.iface.ClassDef
import java.io.File
import java.security.MessageDigest

private const val ANALYSIS = "${Constants.EXTENSION_PACKAGE}/stockfish/Analysis;"
private const val BOARD_STATE_PACKAGE = "Lcom/chess/chessboard/vm/movesinput/"
private const val V2_BOARD = "Lcom/chess/chessboard/v2/ChessBoardView;"

/** SHA-256 of the official Stockfish 19 Android arm64 binary. */
private const val STOCKFISH_SHA256 =
    "ffd8fc2004d3d19f9fdab95d84c92709aea92e8d3af405eda0b281b23cf1daf8"

/**
 * Adds the already-extracted Stockfish binary from shared storage to the patched APK.
 * No network download is performed.
 */
private val stockfishResourcePatch = patch(
    description = "Adds the official Stockfish 19 from local storage.",
) {
    execute {
        val engine = File(
            "/storage/emulated/0/cp/stockfish/stockfish-android-arm64-universal"
        )

        if (!engine.isFile) {
            throw PatchException(
                "Stockfish binary not found: ${engine.absolutePath}"
            )
        }

        val actualHash = sha256(engine)
        if (actualHash != STOCKFISH_SHA256) {
            throw PatchException(
                "Stockfish SHA-256 mismatch: $actualHash (expected $STOCKFISH_SHA256)"
            )
        }

        // Android extracts native libraries into the one folder an app may run programs from.
        val target = resourceFile("lib/arm64-v8a/libstockfish.so")
        target.parentFile.mkdirs()
        engine.copyTo(target, overwrite = true)
    }
}

private const val BUFFER = 64 * 1024

private fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(BUFFER)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return hex(digest.digest())
}

private fun hex(bytes: ByteArray): String {
    val digits = "0123456789abcdef"
    val out = StringBuilder(bytes.size * 2)
    for (byte in bytes) {
        val value = byte.toInt() and 0xFF
        out.append(digits[value shr 4]).append(digits[value and 0xF])
    }
    return out.toString()
}

@Suppress("unused")
val stockfishPatch = patch(
    name = "Stockfish analysis",
    description = "Stockfish 19 NNUE offline (arm64): 3-color MultiPV best-move arrows and eval bar on " +
        "analysis boards, bot games, archived games, game explorer, and Game Review. Includes Hide " +
        "Opponent Arrows, optional Mate Announcement banner, and long-press / double-tap top-bar " +
        "controls. Never activates in live online human matches. Stockfish is loaded from local storage.",
) {
    compatibleWith(Constants.COMPATIBILITY)

    dependsOn(settingsPatch, stockfishResourcePatch)

    execute {
        markFeaturePatched("stockfishPatched")

        val positionType = mutableClassDefBy(V2_BOARD).methods
            .single { it.name == "getPosition" && it.parameterTypes.isEmpty() }.returnType

        // The older board's view state: the moves-input class holding a position, with a setter for it.
        fun ClassDef.setsPosition() = methods.any { method ->
            method.name != "<init>" && method.returnType == "V" &&
                method.parameterTypes.map { it.toString() } == listOf(positionType) &&
                method.implementation != null
        }

        val states = mutableListOf<ClassDef>()
        classDefForEach { classDef ->
            if (classDef.type.startsWith(BOARD_STATE_PACKAGE) && classDef.setsPosition() &&
                classDef.methods.any {
                    it.name == "getPosition" && it.returnType == positionType && it.implementation != null
                }
            ) {
                states += classDef
            }
        }

        val state = mutableClassDefBy(
            states.singleOrNull()
                ?: throw PatchException("Expected one board view state, found ${states.size}")
        )

        // The position's FEN: the one no-argument String method of its (obfuscated) interface.
        val position = classDefByOrNull { it.type == positionType }
            ?: throw PatchException("The position type $positionType was not found")

        val fen = position.methods.filter {
            it.parameterTypes.isEmpty() &&
                it.returnType == "Ljava/lang/String;" &&
                it.name != "toString"
        }.singleOrNull() ?: throw PatchException("The position's FEN getter was not found")

        mutableClassDefBy(ANALYSIS).methods
            .first { it.name == "fenMethod" }
            .returnString(fen.name)

        // Every new position reaches the analysis: through the older board's view state, and the
        // newer v2 board's own setter (archived games).
        state.methods.single {
            it.name != "<init>" &&
                it.returnType == "V" &&
                it.parameterTypes.map { type -> type.toString() } == listOf(positionType)
        }.addInstructions(
            0,
            "invoke-static/range { p1 .. p1 }, $ANALYSIS->onPosition(Ljava/lang/Object;)V"
        )

        mutableClassDefBy(V2_BOARD).methods.single {
            it.name == "setPosition" &&
                it.parameterTypes.map { type -> type.toString() } == listOf(positionType)
        }.addInstructions(
            0,
            "invoke-static/range { p1 .. p1 }, $ANALYSIS->onPosition(Ljava/lang/Object;)V"
        )
    }
}
