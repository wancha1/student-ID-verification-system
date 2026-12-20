package com.example.camera

import android.media.Image
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Shared camera-frame conversion used by the live analyzer and instrumented decoder tests. */
internal fun inputImageFromCameraFrame(mediaImage: Image, rotationDegrees: Int): InputImage =
    InputImage.fromMediaImage(mediaImage, rotationDegrees)

class QrBarcodeAnalyzer(
    private val onBarcodeDetected: (String) -> Unit
) : ImageAnalysis.Analyzer {

    private val scanner = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build()
    )
    private val isScanningEnabled = AtomicBoolean(true)
    private val isClosed = AtomicBoolean(false)
    private val scanCooldown = ScanCooldownGate(SCAN_COOLDOWN_MS)

    fun setScanningEnabled(enabled: Boolean) {
        if (!isClosed.get()) isScanningEnabled.set(enabled)
    }

    fun close() {
        if (isClosed.compareAndSet(false, true)) {
            isScanningEnabled.set(false)
            runCatching { scanner.close() }
        }
    }

    @OptIn(ExperimentalGetImage::class)
    override fun analyze(imageProxy: ImageProxy) {
        if (isClosed.get() || !isScanningEnabled.get()) {
            imageProxy.close()
            return
        }

        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }

        val image = try {
            inputImageFromCameraFrame(mediaImage, imageProxy.imageInfo.rotationDegrees)
        } catch (_: Exception) {
            imageProxy.close()
            return
        }

        // CameraX requires every delivered frame to be closed exactly once,
        // including synchronous ML Kit submission failures.
        val frameClosed = AtomicBoolean(false)
        fun closeFrame() {
            if (frameClosed.compareAndSet(false, true)) imageProxy.close()
        }

        try {
            scanner.process(image)
                .addOnSuccessListener { barcodes ->
                    if (isClosed.get() || !isScanningEnabled.get()) return@addOnSuccessListener

                    // elapsedRealtime is monotonic; wall-clock adjustments must
                    // not extend or bypass the duplicate-scan cooldown.
                    val now = SystemClock.elapsedRealtime()
                    for (barcode in barcodes) {
                        val rawValue = barcode.rawValue ?: barcode.displayValue
                        if (!rawValue.isNullOrBlank() && scanCooldown.tryAcquire(now)) {
                            isScanningEnabled.set(false)
                            onBarcodeDetected(rawValue)
                            break
                        }
                    }
                }
                .addOnFailureListener {
                    // Ignore transient analysis frame failures; the frame is
                    // still released by the completion listener below.
                }
                .addOnCompleteListener {
                    closeFrame()
                }
        } catch (_: Exception) {
            // ML Kit can reject submission synchronously, e.g. during teardown.
            closeFrame()
        }
    }

    private companion object {
        const val SCAN_COOLDOWN_MS = 1200L
    }
}

/**
 * Atomically admits at most one successful scan per cooldown window.
 * The observed timestamp must be reused for compareAndSet; reading it again
 * after the cooldown check can allow two concurrent ML Kit callbacks through.
 */
internal class ScanCooldownGate(
    private val cooldownMs: Long
) {
    private val lastAcceptedAtMs = AtomicLong(NO_SCAN)

    fun tryAcquire(nowMs: Long): Boolean {
        while (true) {
            val previous = lastAcceptedAtMs.get()
            if (previous != NO_SCAN && nowMs - previous < cooldownMs) return false
            if (lastAcceptedAtMs.compareAndSet(previous, nowMs)) return true
        }
    }

    private companion object {
        const val NO_SCAN = Long.MIN_VALUE
    }
}
