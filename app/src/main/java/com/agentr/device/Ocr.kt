package com.agentr.device

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One recognised line; [bounds] are in the pixel space of the analysed bitmap. */
data class OcrLine(val text: String, val bounds: Rect)

/**
 * On-device Latin text recognition (ML Kit, unbundled: the model comes from Google Play services, requested at
 * install time; until it is downloaded, recognition fails and callers report it).
 */
object Ocr {
    private val recognizer: TextRecognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    /** Lines in reading order (top to bottom, then left to right). */
    suspend fun recognize(bitmap: Bitmap): List<OcrLine> = suspendCancellableCoroutine { cont ->
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { result ->
                val lines = result.textBlocks.asSequence()
                    .flatMap { it.lines.asSequence() }
                    .mapNotNull { line ->
                        val box = line.boundingBox ?: return@mapNotNull null
                        line.text.trim().takeIf { it.isNotEmpty() }?.let { OcrLine(it, box) }
                    }
                    .sortedWith(compareBy<OcrLine> { it.bounds.centerY() / ROW_TOLERANCE_PX }.thenBy { it.bounds.left })
                    .toList()
                if (cont.isActive) cont.resume(lines)
            }
            .addOnFailureListener { if (cont.isActive) cont.resumeWithException(it) }
    }

    /** Lines whose vertical centres fall in the same band are treated as one row. */
    private const val ROW_TOLERANCE_PX = 12
}
