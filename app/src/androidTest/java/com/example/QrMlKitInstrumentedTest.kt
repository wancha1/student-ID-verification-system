package com.example

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.util.QrCodeGenerator
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * Exercises the same ML Kit QR decoder used by the CameraX scanner against
 * production QR bitmaps, including the 280px image used by physical card printing.
 *
 * The production print path deliberately omits a center logo to avoid obscuring
 * signed credential modules. This validates image decoding, not camera focus,
 * exposure, permissions, printed-card quality, or a physical-device scan.
 */
@RunWith(AndroidJUnit4::class)
class QrMlKitInstrumentedTest {

    private val payload =
        "LTC:V2:0123456789abcdef:TEST-CARD-000001:2026-01-01:2026-12-31:ZXhhbXBsZS1zaWduYXR1cmU"

    @Test
    fun mlKitDecodesProductionQrBitmapsAtBothSupportedResolutions() {
        // Reuse one native scanner instance for both sizes. Reinitialising
        // ML Kit twice in one emulator process caused instrumentation to exit.
        val scanner = BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .build()
        )
        try {
            assertProductionQrDecodes(scanner, size = 280)
            assertProductionQrDecodes(scanner, size = 500)
        } finally {
            scanner.close()
        }
    }

    private fun assertProductionQrDecodes(
        scanner: com.google.mlkit.vision.barcode.BarcodeScanner,
        size: Int
    ) {
        val bitmap = QrCodeGenerator.generateQrBitmap(
            content = payload,
            size = size,
            addLtcLogo = false
        )
        assertNotNull("Production QR generator must return a bitmap", bitmap)
        try {
            // ML Kit's first invocation initializes its bundled TFLite/barhopper
            // runtime. On cold, software-emulated CI devices this can exceed a
            // minute even when the QR is valid. Await the Task before recycling
            // the source bitmap so native decoding cannot race cleanup.
            val barcodes = Tasks.await(
                scanner.process(InputImage.fromBitmap(bitmap!!, 0)),
                180,
                TimeUnit.SECONDS
            )

            val qr = barcodes.firstOrNull {
                it.format == Barcode.FORMAT_QR_CODE
            }
            assertNotNull("ML Kit must detect a QR barcode at $size px", qr)
            assertEquals("ML Kit must recover the exact signed-card payload", payload, qr?.rawValue)
        } finally {
            bitmap?.recycle()
        }
    }
}
