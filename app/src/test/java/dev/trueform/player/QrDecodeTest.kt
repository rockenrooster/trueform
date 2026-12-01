package dev.trueform.player

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import dev.trueform.player.ui.sync.decodeQr
import dev.trueform.player.ui.sync.qrReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Pairing's QR reading (ui/sync/QrScanner.kt): a camera frame's luminance plane as CameraX hands it over. */
class QrDecodeTest {
    /** A [width] x [height] frame, rows [stride] bytes apart, light, with [text] as a dark QR code in the middle. */
    private fun frame(text: String?, width: Int, height: Int, stride: Int): ByteArray {
        val y = ByteArray(stride * height) { 200.toByte() }
        if (text != null) {
            val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 300, 300)
            val ox = (width - m.width) / 2
            val oy = (height - m.height) / 2
            for (r in 0 until m.height) for (c in 0 until m.width) if (m[c, r]) y[(oy + r) * stride + ox + c] = 20
        }
        return y
    }

    @Test fun readsThePairingLinkFromAFrameWithPaddedRows() {
        val link = "trueform://pair?server=http%3A%2F%2F192.168.1.20%3A8433&code=VLJ42UED"
        assertEquals(link, decodeQr(frame(link, 640, 480, 704), 704, 640, 480, qrReader()))
    }

    @Test fun aFrameWithoutACodeReadsNothing() {
        assertNull(decodeQr(frame(null, 640, 480, 640), 640, 640, 480, qrReader()))
    }
}
