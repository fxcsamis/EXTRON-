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

    private val MODEL_FILES = arrayOf("am/final.mdl", "graph/Gr.fst", "graph/HCLr.fst", "conf/mfcc.conf")
    private val SPK_FILES = arrayOf("final.ext.raw", "mean.vec", "transform.mat")

    internal fun hasAll(dir: File, files: Array<String>): Boolean =
        files.all { rel ->
            val f = File(dir, rel)
            f.exists() && f.isFile && f.length() > 0L
        }

    @Suppress("DEPRECATION")
    private fun buildStamp(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString()
    } catch (_: Exception) {
        "0"
    }

    private fun ensureUnpacked(context: Context, assetDir: String, targetDir: File, required: Array<String>) {
        val stamp = buildStamp(context)
        val stampFile = File(targetDir, ".build_stamp")
        val existingStamp = try {
            if (stampFile.isFile) stampFile.readText().trim() else null
        } catch (_: Exception) {
            null
        }
        if (hasAll(targetDir, required) && existingStamp == stamp) {
            Log.i(TAG, "Vosk assets already unpacked at: ${targetDir.absolutePath}")
            return
        }

        Log.i(TAG, "Unpacking Vosk assets ($assetDir) to internal storage: ${targetDir.absolutePath}")
        targetDir.deleteRecursively()
        targetDir.mkdirs()
        copyAssetFolder(context.assets, assetDir, targetDir)
        if (!hasAll(targetDir, required)) {
            targetDir.deleteRecursively()
            throw IllegalStateException("Vosk asset unpack incomplete for $assetDir")
        }
        stampFile.writeText(stamp)
        Log.i(TAG, "Vosk assets ($assetDir) unpacked successfully.")
    }

    fun init(context: Context, scope: CoroutineScope) {
        if (model != null && (speakerModel != null || speakerLoadFailed)) return
        if (!isInitializing.compareAndSet(false, true)) return

        scope.launch(Dispatchers.IO) {
            try {
                // 1. Unpack & load speech recognition model only if not yet loaded
                if (model == null) {
                    val targetDir = File(context.filesDir, "vosk-model")
                    ensureUnpacked(context, "model-en-us", targetDir, MODEL_FILES)
                    val loadedModel = Model(targetDir.absolutePath)
                    model = loadedModel
                    _isModelReady.value = true
                    Log.i(TAG, "Vosk Model ready in memory!")
                }

                // 2. Unpack & load speaker recognition model (x-vector extractor) only if not yet loaded
                if (speakerModel == null) {
                    try {
                        val spkTargetDir = File(context.filesDir, "vosk-spk-model")
                        ensureUnpacked(context, "model-spk", spkTargetDir, SPK_FILES)
                        val loadedSpk = SpeakerModel(spkTargetDir.absolutePath)
                        speakerModel = loadedSpk
                        _isSpeakerModelReady.value = true
                        Log.i(TAG, "Vosk SpeakerModel ready in memory!")
                    } catch (e: Throwable) {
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
            try {
                assetManager.open(fromAssetPath).use { input ->
                    toDir.parentFile?.mkdirs()
                    FileOutputStream(toDir).use { output ->
                        input.copyTo(output)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not copy asset $fromAssetPath: ${e.message}")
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
