package net.pitlane.transfer

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout

/** A camera2 QR preview that stays in the Pitlane activity. All public methods use the UI thread. */
class QrScannerView(
    context: Context,
    private val onCode: (String) -> Unit,
    private val onError: (String) -> Unit
) : FrameLayout(context) {
    private val preview = TextureView(context)
    @Volatile private var started = false
    @Volatile private var generation = 0
    @Volatile var cameraStreaming = false
        private set
    private var thread: HandlerThread? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null

    init { addView(preview, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)) }

    fun start() {
        if (started) return
        started = true
        val token = ++generation
        preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = open(token)
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                stop()
                return true
            }
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }
        if (preview.isAvailable) open(token)
    }

    fun stop() {
        if (!started && thread == null) return
        started = false
        generation++
        cameraStreaming = false
        preview.surfaceTextureListener = null
        session?.close(); session = null
        camera?.close(); camera = null
        reader?.close(); reader = null
        thread?.quitSafely(); thread = null
    }

    private fun open(token: Int) {
        if (!started || token != generation || thread != null) return
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            fail(token, "Camera permission is missing.")
            return
        }
        try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull() ?: throw IllegalStateException("No camera found.")
            val sizes = manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.YUV_420_888)
                ?: throw IllegalStateException("Camera preview is unavailable.")
            val size = sizes.minByOrNull { kotlin.math.abs(it.width.toLong() * it.height - 1280L * 720) }
                ?: throw IllegalStateException("Camera preview is unavailable.")
            val worker = HandlerThread("pitlane-qr").apply { start() }
            thread = worker
            val handler = Handler(worker.looper)
            val frames = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
            reader = frames
            val decoder = QrFrameDecoder()
            var lastDecodeAt = 0L
            var previousCode: String? = null
            var previousCodeAt = 0L
            frames.setOnImageAvailableListener({ source ->
                val image = source.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    if (!started || token != generation) return@setOnImageAvailableListener
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastDecodeAt < 200) return@setOnImageAvailableListener
                    lastDecodeAt = now
                    val plane = image.planes[0]
                    val width = image.width
                    val height = image.height
                    val bytes = ByteArray(width * height)
                    val buffer = plane.buffer
                    val stride = plane.rowStride
                    val pixel = plane.pixelStride
                    for (y in 0 until height) {
                        val row = y * stride
                        for (x in 0 until width) bytes[y * width + x] = buffer.get(row + x * pixel)
                    }
                    val code = decoder.decode(bytes, width, height)
                    if (code != null) {
                        if (code != previousCode || now - previousCodeAt >= 1500) {
                            previousCode = code
                            previousCodeAt = now
                            post { if (started && token == generation) onCode(code) }
                        }
                    }
                } catch (error: Exception) {
                    fail(token, error.message ?: "Camera frame failed.")
                } finally { image.close() }
            }, handler)
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (!started || token != generation) { device.close(); return }
                    camera = device
                    try {
                        val texture = preview.surfaceTexture ?: throw IllegalStateException("Camera preview disappeared.")
                        texture.setDefaultBufferSize(size.width, size.height)
                        val surface = Surface(texture)
                        val frameSurface = frames.surface
                        device.createCaptureSession(listOf(surface, frameSurface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(capture: CameraCaptureSession) {
                                if (!started || token != generation) { capture.close(); surface.release(); return }
                                session = capture
                                try {
                                    val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                        addTarget(surface)
                                        addTarget(frameSurface)
                                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                    }.build()
                                    capture.setRepeatingRequest(request, null, handler)
                                    cameraStreaming = true
                                } catch (error: Exception) { fail(token, error.message ?: "Camera preview failed.") }
                            }
                            override fun onConfigureFailed(capture: CameraCaptureSession) {
                                capture.close(); fail(token, "Camera preview failed.")
                            }
                            override fun onClosed(capture: CameraCaptureSession) { surface.release() }
                        }, handler)
                    } catch (error: Exception) { fail(token, error.message ?: "Camera preview failed.") }
                }
                override fun onDisconnected(device: CameraDevice) { device.close(); fail(token, "Camera disconnected.") }
                override fun onError(device: CameraDevice, error: Int) { device.close(); fail(token, "Camera error $error.") }
            }, handler)
        } catch (error: Exception) { fail(token, error.message ?: "Camera could not open.") }
    }

    private fun fail(token: Int, message: String) {
        post { if (started && token == generation) onError(message) }
    }
}
