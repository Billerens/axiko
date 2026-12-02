package app.axiko.sense

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import app.axiko.App
import app.axiko.core.Pages
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * The phone's camera as a picture in the browser: `/__axiko/camera?facing=back|front` (see Lan)
 * sends JPEG frames for as long as somebody looks. The camera opens with the first viewer and
 * closes a little after the last one left; the frames are never kept.
 */
object PhoneCamera {
    /** The longer side of a frame, at most; the camera picks its nearest size. */
    private const val LONG_SIDE = 1280

    /** With nobody looking for this long the camera is let go. */
    private const val LINGER_MS = 3_000L

    private const val JPEG_QUALITY: Byte = 70
    private const val BOUNDARY = "axikoframe"
    private val HEAD = ("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=$BOUNDARY\r\n" +
        "Cache-Control: no-store\r\nConnection: close\r\n\r\n--$BOUNDARY\r\n").toByteArray()
    private val TAIL = "\r\n--$BOUNDARY\r\n".toByteArray()

    private val app get() = App.instance
    private val hub = FrameHub()
    private val viewers = AtomicInteger()
    private val thread = HandlerThread("axiko-camera").apply { start() }
    private val handler = Handler(thread.looper)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var openId: String? = null
    private var wanted = "back"

    @Volatile
    private var failure: String? = null

    private fun granted() = app.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun manager() = app.getSystemService(CameraManager::class.java)

    private fun facingOf(id: String): String = when (manager().getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)) {
        CameraCharacteristics.LENS_FACING_FRONT -> "front"
        CameraCharacteristics.LENS_FACING_BACK -> "back"
        else -> "external"
    }

    /** `{allowed, on, facing, cameras: ["back", "front", …]}`. */
    fun status(): JSONObject {
        val facings = runCatching { manager().cameraIdList.map(::facingOf).distinct() }.getOrDefault(emptyList())
        return JSONObject()
            .put("allowed", granted())
            .put("on", device != null)
            .put("facing", wanted)
            .put("cameras", JSONArray(facings))
            .put("error", failure ?: JSONObject.NULL)
    }

    /** Sends frames to one browser until it leaves; `facing` switches the camera for everyone. */
    fun stream(out: OutputStream, facing: String?) {
        if (!granted()) {
            val body = "{\"error\":\"camera\"}".toByteArray()
            out.write(("HTTP/1.1 403 Forbidden\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
            out.write(body)
            out.flush()
            return
        }
        out.write(HEAD)
        out.flush()
        viewers.incrementAndGet()
        handler.post {
            if (facing == "front" || facing == "back" || facing == "external") wanted = facing
            arrange()
        }
        try {
            var seen = -1L
            var quiet = 0
            while (true) {
                val frame = hub.await(seen, 1_000)
                if (frame == null) {
                    // A camera that could not open, or went to another app, sends nothing more.
                    if (failure != null && ++quiet >= 3) break
                    continue
                }
                quiet = 0
                out.write("Content-Type: image/jpeg\r\nContent-Length: ${frame.bytes.size}\r\n\r\n".toByteArray())
                out.write(frame.bytes)
                out.write(TAIL)
                out.flush()
                seen = frame.number
            }
        } catch (gone: IOException) {
            // The browser left.
        } finally {
            viewers.decrementAndGet()
            handler.postDelayed({ arrange() }, LINGER_MS)
        }
    }

    /** Opens, switches or closes the camera to match who looks. On the camera thread. */
    private fun arrange() {
        if (viewers.get() <= 0) {
            close()
            return
        }
        val id = runCatching { manager().cameraIdList.firstOrNull { facingOf(it) == wanted } ?: manager().cameraIdList.firstOrNull() }.getOrNull()
        if (id == null) {
            failure = "Камера не найдена"
            hub.nudge()
            return
        }
        // Open, or still opening (the reader is made first): nothing to do.
        if (id == openId && reader != null && failure == null) return
        close()
        open(id)
    }

    @SuppressLint("MissingPermission")
    private fun open(id: String) {
        failure = null
        openId = id
        val characteristics = manager().getCameraCharacteristics(id)
        val sizes = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.JPEG).orEmpty()
        val size = sizes.filter { maxOf(it.width, it.height) <= LONG_SIDE }.maxByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { it.width * it.height }
            ?: run {
                failure = "Камера не дала картинку"
                return
            }
        val orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val images = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
        images.setOnImageAvailableListener({ source ->
            val image = runCatching { source.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                hub.publish(bytes, image.width, image.height)
            } finally {
                image.close()
            }
        }, handler)
        reader = images
        try {
            manager().openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (openId != id || viewers.get() <= 0) {
                        camera.close()
                        return
                    }
                    device = camera
                    Pages.broadcast("phone.camera", status().toString())
                    @Suppress("DEPRECATION")
                    camera.createCaptureSession(listOf(images.surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(made: CameraCaptureSession) {
                            if (device !== camera) {
                                made.close()
                                return
                            }
                            session = made
                            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(images.surface)
                                set(CaptureRequest.JPEG_QUALITY, JPEG_QUALITY)
                                set(CaptureRequest.JPEG_ORIENTATION, orientation)
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            }.build()
                            runCatching { made.setRepeatingRequest(request, null, handler) }
                                .onFailure { fail("Камера не дала картинку") }
                        }

                        override fun onConfigureFailed(made: CameraCaptureSession) = fail("Камера не дала картинку")
                    }, handler)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (device === camera) fail("Камерой пользуется другое приложение")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (device === camera || device == null) {
                        fail(if (error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE) "Камерой пользуется другое приложение" else "Камера не открылась")
                    }
                }
            }, handler)
        } catch (error: Exception) {
            fail("Камера не открылась")
        }
    }

    private fun fail(text: String) {
        failure = text
        close()
        hub.nudge()
    }

    private fun close() {
        val was = device != null
        runCatching { session?.close() }
        runCatching { device?.close() }
        runCatching { reader?.close() }
        session = null
        device = null
        reader = null
        openId = null
        hub.clear()
        if (was) Pages.broadcast("phone.camera", status().toString())
    }
}
