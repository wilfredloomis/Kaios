package com.kaios.runner.services

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class CameraService(private val context: Context) {

    private val TAG = "CameraService"
    private var cameraManager: CameraManager? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private var photoDir: File = File(context.cacheDir, "camera")

    /**
     * Held as a field purely so [closeCamera] can release it. As a local it survived every
     * capture, leaking a full JPEG-sized native graphic buffer per photo taken.
     */
    private var imageReader: ImageReader? = null

    fun setPhotoDirectory(dir: File) {
        photoDir = dir
        photoDir.mkdirs()
    }

    /**
     * Returns a photo [File] by filename if it exists in the photo directory.
     * Used by the loopback server to serve captured photos to the web page.
     */
    fun getPhotoFile(filename: String): File? {
        val safeName = filename.replace("..", "").replace("/", "").replace("\\", "")
        if (safeName.isBlank()) return null
        val file = File(photoDir, safeName)
        return if (file.isFile && file.canonicalPath.startsWith(photoDir.canonicalPath)) file else null
    }

    fun takePhoto(): String? {
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<String?>()

        try {
            cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = findBackCamera() ?: findFrontCamera()
            if (cameraId == null) {
                Log.e(TAG, "No camera found on device")
                return null
            }

            startBackgroundThread()

            cameraManager?.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    captureStill(device, cameraId, resultRef, latch)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    cameraDevice = null
                    latch.countDown()
                }

                override fun onError(device: CameraDevice, error: Int) {
                    Log.e(TAG, "Camera error: $error")
                    device.close()
                    cameraDevice = null
                    latch.countDown()
                }
            }, backgroundHandler)

            latch.await(8, TimeUnit.SECONDS)
        } catch (e: SecurityException) {
            Log.e(TAG, "Camera permission denied", e)
        } catch (e: Exception) {
            Log.e(TAG, "takePhoto failed", e)
        }

        closeCamera()
        return resultRef.get()
    }

    private fun findBackCamera(): String? {
        return cameraManager?.cameraIdList?.firstOrNull { id ->
            val characteristics = cameraManager?.getCameraCharacteristics(id)
            characteristics?.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }
    }

    private fun findFrontCamera(): String? {
        return cameraManager?.cameraIdList?.firstOrNull()
    }

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("CameraBg").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
    }

    /**
     * Reads the sensor orientation for the given camera so JPEG output is correctly rotated.
     */
    private fun getSensorOrientation(cameraId: String): Int {
        return try {
            val characteristics = cameraManager?.getCameraCharacteristics(cameraId)
            characteristics?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        } catch (e: Exception) {
            Log.w(TAG, "Could not read sensor orientation, defaulting to 90", e)
            90
        }
    }

    private fun captureStill(
        device: CameraDevice,
        cameraId: String,
        resultRef: AtomicReference<String?>,
        latch: CountDownLatch
    ) {
        try {
            val characteristics = cameraManager?.getCameraCharacteristics(device.id)
            val streamConfig = characteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val largestJpeg = streamConfig?.getOutputSizes(ImageFormat.JPEG)
                ?.maxByOrNull { it.width * it.height }
            val width = largestJpeg?.width ?: 1920
            val height = largestJpeg?.height ?: 1080

            // Any reader from a previous capture is released before a new one replaces it.
            runCatching { imageReader?.close() }
            val imageReader = ImageReader.newInstance(width, height, ImageFormat.JPEG, 1)
            this.imageReader = imageReader
            val photoFile = File(photoDir, "photo_${UUID.randomUUID()}.jpg")

            imageReader.setOnImageAvailableListener({ reader ->
                val image: Image? = reader.acquireLatestImage()
                if (image != null) {
                    try {
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        FileOutputStream(photoFile).use { it.write(bytes) }
                        resultRef.set(photoFile.name)
                        Log.d(TAG, "Photo saved: ${photoFile.absolutePath}")
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to save photo", e)
                    } finally {
                        image.close()
                    }
                }
                latch.countDown()
            }, backgroundHandler)

            device.createCaptureSession(
                listOf(imageReader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        try {
                            val requestBuilder = device.createCaptureRequest(
                                CameraDevice.TEMPLATE_STILL_CAPTURE
                            )
                            requestBuilder.addTarget(imageReader.surface)
                            requestBuilder.set(
                                CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_AUTO
                            )
                            requestBuilder.set(
                                CaptureRequest.JPEG_ORIENTATION,
                                getSensorOrientation(cameraId)
                            )
                            session.capture(requestBuilder.build(), null, backgroundHandler)
                        } catch (e: Exception) {
                            Log.e(TAG, "Capture trigger failed", e)
                            latch.countDown()
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e(TAG, "Session configuration failed")
                        latch.countDown()
                    }
                },
                backgroundHandler
            )
        } catch (e: Exception) {
            Log.e(TAG, "captureStill failed", e)
            latch.countDown()
        }
    }

    private fun closeCamera() {
        // Order matters: the reader's surface is a capture target, so the session and device
        // have to let go of it before it is closed. The background thread goes last because
        // the reader's image-available listener is dispatched on it.
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        backgroundThread?.quitSafely()
        backgroundThread = null
        backgroundHandler = null
    }
}
