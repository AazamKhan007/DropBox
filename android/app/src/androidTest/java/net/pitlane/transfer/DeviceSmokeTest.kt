package net.pitlane.transfer

import android.content.Intent
import android.Manifest
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class DeviceSmokeTest {
    @Test fun scanningQrKeepsPitlaneOpen() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }) as MainActivity
        try {
            instrumentation.waitForIdleSync()
            fun findScanButton(view: View): Button? {
                if (view is Button && view.text.toString() == "Scan receiver QR") return view
                if (view is ViewGroup) for (index in 0 until view.childCount) {
                    findScanButton(view.getChildAt(index))?.let { return it }
                }
                return null
            }
            instrumentation.runOnMainSync {
                assertNotNull(findScanButton(activity.window.decorView))
                findScanButton(activity.window.decorView)!!.performClick()
            }
            instrumentation.waitForIdleSync()
            val deadline = SystemClock.uptimeMillis() + 6000
            var streaming = false
            while (SystemClock.uptimeMillis() < deadline) {
                instrumentation.runOnMainSync {
                    fun findScanner(view: View): QrScannerView? {
                        if (view is QrScannerView) return view
                        if (view is ViewGroup) for (index in 0 until view.childCount) {
                            findScanner(view.getChildAt(index))?.let { return it }
                        }
                        return null
                    }
                    streaming = findScanner(activity.window.decorView)?.cameraStreaming == true
                }
                if (streaming) break
                SystemClock.sleep(100)
            }
            assertFalse("QR scanner must not close Pitlane", activity.isFinishing || activity.isDestroyed)
            assertTrue("Camera preview must start after tapping QR", streaming)
            val invitation = "dropbox-v1://192.168.1.12:43000/${"ab".repeat(32)}/${"cd".repeat(32)}"
            instrumentation.runOnMainSync {
                fun allViews(view: View): List<View> = listOf(view) +
                    (if (view is ViewGroup) (0 until view.childCount).flatMap { allViews(view.getChildAt(it)) } else emptyList())
                activity.applyScannedCode("https://pitlane-share.vercel.app/#test-room")
                val views = allViews(activity.window.decorView)
                assertTrue("Website QR needs visible guidance", views.filterIsInstance<TextView>().any {
                    it.visibility == View.VISIBLE && it.text.contains("Both devices must use Pitlane Web")
                })
                assertTrue("Website QR must not fill native code", views.filterIsInstance<EditText>().all { it.text.isEmpty() })
                activity.applyScannedCode(invitation)
                assertTrue("Native QR must visibly fill the receiver code", views.filterIsInstance<EditText>().any {
                    it.text.toString() == invitation && it.transformationMethod == null
                })
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test fun launchAndTransferOnAndroid() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
        instrumentation.waitForIdleSync()
        assertNotNull(activity.window.decorView)
        val pool = Executors.newSingleThreadExecutor()
        val invitation = CompletableFuture<String>()
        val receiver = TransferEngine({}, { _, _ -> })
        val directory = File(context.cacheDir, "test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val source = File(directory, "android-sample.bin")
            val payload = ByteArray(1024 * 1024 + 17) { (it % 251).toByte() }
            source.writeBytes(payload)
            val destination = File(directory, "incoming")
            val result = pool.submit<File> {
                receiver.receive(destination, "127.0.0.1") { invitation.complete(it) }
            }
            TransferEngine({}, { _, _ -> }).send(source, invitation.get(15, TimeUnit.SECONDS))
            val saved = result.get(15, TimeUnit.SECONDS)
            assertArrayEquals(payload, saved.readBytes())
        } finally {
            receiver.cancel()
            pool.shutdownNow()
            instrumentation.runOnMainSync { activity.finish() }
            directory.deleteRecursively()
        }
    }
}
