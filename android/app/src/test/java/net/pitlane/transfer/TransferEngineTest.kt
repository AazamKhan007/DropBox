package net.pitlane.transfer

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Exercises the exact Kotlin engine shipped in the APK against the real Rust CLI. */
class TransferEngineTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun engineBinary(): String {
        val binary = System.getenv("PITLANE_ENGINE")
        assumeTrue("Set PITLANE_ENGINE to run desktop interoperability checks", !binary.isNullOrBlank())
        require(File(binary!!).isFile) { "PITLANE_ENGINE does not point to a desktop executable" }
        return binary
    }

    private fun sample(name: String): File = temporary.newFile(name).apply {
        writeBytes(ByteArray(4 * 1024 * 1024 + 17) { (it % 251).toByte() })
    }

    private fun engine() = TransferEngine({}, { _, _ -> })

    @Test(timeout = 60000)
    fun kotlinSenderTransfersOriginalBytesToDesktopReceiver() {
        val binary = engineBinary()
        val source = sample("android-to-desktop.bin")
        val destination = temporary.newFolder("desktop")
        Desktop(binary, "receive", "--output", destination.path, "--listen", "127.0.0.1:0").use { desktop ->
            val invitation = desktop.event("invitation").getString("value")
            engine().send(source, invitation)
            desktop.assertSuccess()
            assertArrayEquals(source.readBytes(), File(destination, source.name).readBytes())
        }
    }

    @Test(timeout = 60000)
    fun desktopSenderTransfersOriginalBytesToKotlinReceiver() {
        val binary = engineBinary()
        val source = sample("desktop-to-android.bin")
        val destination = temporary.newFolder("android")
        val receiver = engine()
        val invitation = CompletableFuture<String>()
        val result = CompletableFuture<File>()
        val worker = thread(name = "kotlin-receiver", isDaemon = true) {
            try {
                result.complete(receiver.receive(destination, "127.0.0.1") { invitation.complete(it) })
            } catch (failure: Throwable) {
                invitation.completeExceptionally(failure)
                result.completeExceptionally(failure)
            }
        }
        try {
            Desktop(binary, "send", source.path, "--invite-stdin").use { desktop ->
                desktop.process.outputStream.bufferedWriter().use {
                    it.write(invitation.get(20, TimeUnit.SECONDS))
                    it.newLine()
                }
                desktop.assertSuccess()
            }
            val received = result.get(20, TimeUnit.SECONDS)
            assertEquals(source.name, received.name)
            assertArrayEquals(source.readBytes(), received.readBytes())
        } finally {
            receiver.cancel()
            worker.join(5000)
        }
    }

    @Test(timeout = 30000)
    fun cancelStopsAWaitingReceiverAndReleasesItsListener() {
        val receiver = engine()
        val invitation = CompletableFuture<String>()
        val finished = CompletableFuture<File>()
        val worker = thread(name = "cancel-receiver", isDaemon = true) {
            try {
                finished.complete(receiver.receive(temporary.newFolder("cancelled"), "127.0.0.1") {
                    invitation.complete(it)
                })
            } catch (failure: Throwable) {
                invitation.completeExceptionally(failure)
                finished.completeExceptionally(failure)
            }
        }
        try {
            invitation.get(15, TimeUnit.SECONDS)
            receiver.cancel()
            var cancelled = false
            try {
                finished.get(5, TimeUnit.SECONDS)
            } catch (_: ExecutionException) {
                cancelled = true
            }
            assertTrue("Cancelled receive should finish without publishing a file", cancelled)
            worker.join(5000)
            assertTrue("Cancellation must stop the receive worker", !worker.isAlive)
        } finally {
            receiver.cancel()
        }
    }

    @Test(timeout = 30000)
    fun rejectedSenderReportsCauseWithoutLeakingInvitation() {
        val phases = LinkedBlockingQueue<String>()
        val receiver = TransferEngine({ phases.put(it) }, { _, _ -> })
        val invitation = CompletableFuture<String>()
        val worker = thread(name = "rejected-sender-receiver", isDaemon = true) {
            try {
                receiver.receive(temporary.newFolder("rejected"), "127.0.0.1") { invitation.complete(it) }
            } catch (_: Exception) { /* Cancellation closes the waiting listener. */ }
        }
        try {
            val code = invitation.get(15, TimeUnit.SECONDS)
            val wrongCode = code.dropLast(1) + if (code.last() == '0') "1" else "0"
            try { engine().send(sample("rejected.bin"), wrongCode) } catch (_: Exception) {}
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var failure = ""
            while (System.nanoTime() < deadline) {
                val phase = phases.poll(100, TimeUnit.MILLISECONDS) ?: continue
                if (phase.startsWith("Transfer interrupted:")) { failure = phase; break }
            }
            assertTrue("Receiver should explain the rejected sender", failure.contains("invitation was rejected"))
            assertTrue("Receiver status must not reveal the invitation", !failure.contains(code))
            assertTrue("Receiver status must not reveal the secret token", !failure.contains(code.substringAfterLast('/')))
        } finally {
            receiver.cancel()
            worker.join(5000)
        }
    }

    private class Desktop(binary: String, vararg arguments: String) : AutoCloseable {
        val process: Process = ProcessBuilder(listOf(binary, "--events") + arguments).start()
        private val events = LinkedBlockingQueue<String>()
        private val diagnostics = StringBuilder()
        private val stdout = thread(name = "rust-stdout", isDaemon = true) {
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach { events.put(it) } }
        }
        private val stderr = thread(name = "rust-stderr", isDaemon = true) {
            process.errorStream.bufferedReader().useLines { lines ->
                lines.forEach { if (diagnostics.length < 4096) diagnostics.appendLine(it) }
            }
        }

        fun event(type: String): JSONObject {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (System.nanoTime() < deadline) {
                val line = events.poll(100, TimeUnit.MILLISECONDS) ?: continue
                val event = JSONObject(line)
                if (event.optString("type") == "error") error("Desktop engine failed before $type")
                if (event.optString("type") == type) return event
            }
            error("Desktop engine did not report $type")
        }

        fun assertSuccess() {
            assertTrue("Desktop engine timed out", process.waitFor(25, TimeUnit.SECONDS))
            stdout.join(5000)
            stderr.join(5000)
            assertEquals("Desktop engine failed: $diagnostics", 0, process.exitValue())
            assertTrue("Verified completion event missing",
                events.any { JSONObject(it).optString("type") == "completed" })
        }

        override fun close() {
            if (process.isAlive) process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }
}
