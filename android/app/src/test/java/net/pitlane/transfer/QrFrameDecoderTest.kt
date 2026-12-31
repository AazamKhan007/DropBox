package net.pitlane.transfer

import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QrFrameDecoderTest {
    @Test fun decodesNativeInvitationFromCameraLuminance() {
        val invitation = "dropbox-v1://192.168.1.12:43000/${"ab".repeat(32)}/${"cd".repeat(32)}"
        val matrix = MultiFormatWriter().encode(invitation, BarcodeFormat.QR_CODE, 720, 720)
        val pixels = ByteArray(matrix.width * matrix.height) { index ->
            if (matrix[index % matrix.width, index / matrix.width]) 0.toByte() else 255.toByte()
        }
        assertEquals(invitation, QrFrameDecoder().decode(pixels, matrix.width, matrix.height))
    }

    @Test fun ignoresFrameWithoutQr() {
        assertNull(QrFrameDecoder().decode(ByteArray(320 * 240) { 255.toByte() }, 320, 240))
    }
}
