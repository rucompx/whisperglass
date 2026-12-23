package com.whisperglass.app.audio

import android.content.Context
import java.io.File

/**
 * Copies a bundled ONNX model from the APK assets to app storage (once) and returns the file.
 * The engines take a plain [File], so JVM tests can load the same models without an Android Context.
 */
internal fun extractOnnxAsset(context: Context, assetPath: String, outName: String): File {
    val dir = File(context.filesDir, "onnx_models").apply { mkdirs() }
    val dst = File(dir, outName)
    if (!dst.exists() || dst.length() < 1000) {
        context.assets.open(assetPath).use { inp ->
            dst.outputStream().use { out -> inp.copyTo(out) }
        }
    }
    return dst
}
