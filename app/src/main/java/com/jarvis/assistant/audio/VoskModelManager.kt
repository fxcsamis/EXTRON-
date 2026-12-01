package com.jarvis.assistant.audio

import android.content.Context
import android.content.res.AssetManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.vosk.Model
import org.vosk.SpeakerModel
import java.io.File
import java.io.FileOutputStream

object VoskModelManager {
    private const val TAG = "VoskModelManager"

    private val _isModelReady = MutableStateFlow(false)
    val isModelReady: StateFlow<Boolean> = _isModelReady.asStateFlow()

    private val _isSpeakerModelReady = MutableStateFlow(false)
    val isSpeakerModelReady: StateFlow<Boolean> = _isSpeakerModelReady.asStateFlow()

    @Volatile
    var model: Model? = null
        private set

    @Volatile
    var speakerModel: SpeakerModel? = null
        private set

    @Volatile
    private var speakerLoadFailed = false

    private val isInitializing = java.util.concurrent.atomic.AtomicBoolean(false)

    private const val MODEL_INTEGRITY_VERSION = "v2-small-en-us-0.15"

    internal val MODEL_FILES = arrayOf(
        "am/final.mdl",
        "conf/mfcc.conf",
        "conf/model.conf",
        "graph/Gr.fst",
        "graph/HCLr.fst",
        "graph/disambig_tid.int",
        "graph/phones/word_boundary.int",
        "ivector/final.dubm",
        "ivector/final.ie",
        "ivector/final.mat",
        "ivector/global_cmvn.stats",
        "ivector/online_cmvn.conf",
        "ivector/splice.conf"
    )

    internal val MODEL_EXPECTED_SIZES: Map<String, Long> = mapOf(
        "am/final.mdl" to 15_962_575L,
        "conf/mfcc.conf" to 131L,
        "conf/model.conf" to 290L,
        "graph/Gr.fst" to 24_013_795L,
        "graph/HCLr.fst" to 22_416_994L,
        "graph/disambig_tid.int" to 102L,
        "graph/phones/word_boundary.int" to 1_761L,
        "ivector/final.dubm" to 168_048L,
        "ivector/final.ie" to 8_288_887L,
        "ivector/final.mat" to 44_975L,
        "ivector/global_cmvn.stats" to 1_080L,
        "ivector/online_cmvn.conf" to 95L,
        "ivector/splice.conf" to 35L
    )

    internal val SPK_FILES = arrayOf("final.ext.raw", "mean.vec", "mfcc.conf", "transform.mat")

    internal val SPK_EXPECTED_SIZES: Map<String, Long> = mapOf(
        "final.ext.raw" to 14_929_171L,
        "mean.vec" to 1_199L,
        "mfcc.conf" to 94L,
        "transform.mat" to 65_551L
    )

    internal fun hasAll(dir: File, files: Array<String>): Boolean =
        files.all { rel ->
            val f = File(dir, rel)
            f.exists() && f.isFile && f.length() > 0L
        }

    internal fun hasExpectedSizes(dir: File, expectedSizes: Map<String, Long>): Boolean =
        expectedSizes.all { (rel, expectedLen) ->
            val f = File(dir, rel)
            f.exists() && f.isFile && f.length() == expectedLen
        }

    @Suppress("DEPRECATION")
    private fun buildStamp(context: Context): String {
        val updateTime = try {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString()
        } catch (_: Exception) {
            "0"
        }
        return "$updateTime:$MODEL_INTEGRITY_VERSION"
    }

    private fun ensureUnpacked(
        context: Context,
        assetDir: String,
        targetDir: File,
        required: Array<String>,
        expectedSizes: Map<String, Long>
    ) {
        val stamp = buildStamp(context)
        val stampFile = File(targetDir, ".build_stamp")
        val existingStamp = try {
            if (stampFile.isFile) stampFile.readText().trim() else null
        } catch (_: Exception) {
            null
        }
        if (hasAll(targetDir, required) && hasExpectedSizes(targetDir, expectedSizes) && existingStamp == stamp) {
            Log.i(TAG, "Vosk assets already unpacked at: ${targetDir.absolutePath}")
            return
        }

        Log.i(TAG, "Unpacking Vosk assets ($assetDir) to internal storage: ${targetDir.absolutePath}")
        targetDir.deleteRecursively()
        targetDir.mkdirs()
        try {
            copyAssetFolder(context.assets, assetDir, targetDir)
            if (!hasAll(targetDir, required) || !hasExpectedSizes(targetDir, expectedSizes)) {
                throw IllegalStateException("Vosk asset unpack incomplete or size mismatch for $assetDir")
            }
            stampFile.writeText(stamp)
            Log.i(TAG, "Vosk assets ($assetDir) unpacked successfully.")
        } catch (t: Throwable) {
            targetDir.deleteRecursively()
            throw t
        }
    }

    fun init(context: Context, scope: CoroutineScope) {
        if (model != null && (speakerModel != null || speakerLoadFailed)) return
        if (!isInitializing.compareAndSet(false, true)) return

        scope.launch(Dispatchers.IO) {
            try {
                // 1. Unpack & load speech recognition model only if not yet loaded
                if (model == null) {
                    val targetDir = File(context.filesDir, "vosk-model")
                    ensureUnpacked(context, "model-en-us", targetDir, MODEL_FILES, MODEL_EXPECTED_SIZES)
                    val loadedModel = try {
                        Model(targetDir.absolutePath)
                    } catch (e: Throwable) {
                        // Invalidate corrupt unpacked cache so a subsequent retry unpacks cleanly.
                        targetDir.deleteRecursively()
                        throw e
                    }
                    model = loadedModel
                    _isModelReady.value = true
                    Log.i(TAG, "Vosk Model ready in memory!")
                }

                // 2. Unpack & load speaker recognition model (x-vector extractor) only if not yet loaded
                if (speakerModel == null) {
                    val spkTargetDir = File(context.filesDir, "vosk-spk-model")
                    try {
                        ensureUnpacked(context, "model-spk", spkTargetDir, SPK_FILES, SPK_EXPECTED_SIZES)
                        val loadedSpk = SpeakerModel(spkTargetDir.absolutePath)
                        speakerModel = loadedSpk
                        _isSpeakerModelReady.value = true
                        Log.i(TAG, "Vosk SpeakerModel ready in memory!")
                    } catch (e: Throwable) {
                        spkTargetDir.deleteRecursively()
                        speakerLoadFailed = true
                        Log.e(TAG, "Failed to load Vosk SpeakerModel: ${e.message}", e)
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "FATAL: Failed to load Vosk model: ${e.message}", e)
            } finally {
                isInitializing.set(false)
            }
        }
    }

    private fun copyAssetFolder(assetManager: AssetManager, fromAssetPath: String, toDir: File) {
        val list = assetManager.list(fromAssetPath)
        if (list.isNullOrEmpty()) {
            assetManager.open(fromAssetPath).use { input ->
                toDir.parentFile?.mkdirs()
                FileOutputStream(toDir).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
        } else {
            toDir.mkdirs()
            for (item in list) {
                val childAsset = if (fromAssetPath.isEmpty()) item else "$fromAssetPath/$item"
                val childTarget = File(toDir, item)
                copyAssetFolder(assetManager, childAsset, childTarget)
            }
        }
    }
}
