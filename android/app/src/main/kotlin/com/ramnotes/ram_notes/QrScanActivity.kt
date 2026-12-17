package com.ramnotes.ram_notes

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.atomic.AtomicBoolean

class QrScanActivity : Activity() {

    private lateinit var rootFrame: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    private val qrReader = QRCodeReader()
    private val found = AtomicBoolean(false)
    private var lastDecodeMs = 0L
    private var surfaceReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        surfaceView = SurfaceView(this)
        val reticleSize = (240 * resources.displayMetrics.density).toInt()
        val reticle = View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke((2 * resources.displayMetrics.density).toInt(), 0xCCFFFFFF.toInt())
                cornerRadius = 16 * resources.displayMetrics.density
            }
        }
        val hintTv = TextView(this).apply {
            text = "Point camera at Laptop Sync QR code"
            setTextColor(Color.WHITE)
            setBackgroundColor(0x88000000.toInt())
            textSize = 15f
            gravity = Gravity.CENTER
            val pad = (14 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }

        rootFrame.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )
        rootFrame.addView(
            reticle,
            FrameLayout.LayoutParams(reticleSize, reticleSize, Gravity.CENTER)
        )
        rootFrame.addView(
            hintTv,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )
        setContentView(rootFrame)

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                ensurePermissionAndOpenCamera()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                closeCamera()
            }
        })
    }

    override fun onResume() {
        super.onResume()
        startBackgroundThread()
        if (surfaceReady) {
            ensurePermissionAndOpenCamera()
        }
    }

    override fun onPause() {
        closeCamera()
        stopBackgroundThread()
        super.onPause()
    }

    private fun startBackgroundThread() {
        if (cameraThread == null) {
            cameraThread = HandlerThread("QrCameraThread").also {
                it.start()
                cameraHandler = Handler(it.looper)
            }
        }
    }

    private fun stopBackgroundThread() {
        cameraThread?.quitSafely()
        try {
            cameraThread?.join()
        } catch (_: InterruptedException) {
        }
        cameraThread = null
        cameraHandler = null
    }

    private fun ensurePermissionAndOpenCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openCamera()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                if (surfaceReady) openCamera()
            } else {
                Toast.makeText(this, "Camera permission is required to scan QR", Toast.LENGTH_SHORT).show()
                setResult(RESULT_CANCELED)
                finish()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (cameraDevice != null || !surfaceReady) return
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val backId = manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: manager.cameraIdList.firstOrNull() ?: return

        val characteristics = manager.getCameraCharacteristics(backId)
        val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val streamMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val previewSize = choosePreviewSize(streamMap, sensorOrientation)
        runOnUiThread {
            applyPreviewAspectRatio(previewSize.width, previewSize.height, sensorOrientation)
        }

        val readerW = minOf(previewSize.width, 1280)
        val readerH = (readerW * previewSize.height) / previewSize.width.coerceAtLeast(1)
        val reader = ImageReader.newInstance(readerW, readerH, ImageFormat.YUV_420_888, 2)
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (found.get()) return@setOnImageAvailableListener
                val now = System.currentTimeMillis()
                if (now - lastDecodeMs < 120L) return@setOnImageAvailableListener
                lastDecodeMs = now

                val yPlane = image.planes[0]
                val w = image.width
                val h = image.height
                val rowStride = yPlane.rowStride
                val buf = yPlane.buffer
                val yBytes = ByteArray(w * h)
                if (rowStride == w) {
                    buf.get(yBytes)
                } else {
                    val rowBuf = ByteArray(rowStride)
                    for (row in 0 until h) {
                        val remaining = buf.remaining()
                        val toRead = minOf(rowStride, remaining)
                        if (toRead < w) break
                        buf.get(rowBuf, 0, toRead)
                        System.arraycopy(rowBuf, 0, yBytes, row * w, w)
                    }
                }

                val source = PlanarYUVLuminanceSource(yBytes, w, h, 0, 0, w, h, false)
                val bitmap = BinaryBitmap(HybridBinarizer(source))
                val decoded = try {
                    qrReader.decode(bitmap).text
                } catch (_: Exception) {
                    null
                } finally {
                    qrReader.reset()
                }

                if (!decoded.isNullOrBlank() && found.compareAndSet(false, true)) {
                    runOnUiThread {
                        setResult(RESULT_OK, Intent().putExtra(EXTRA_QR_TEXT, decoded.trim()))
                        finish()
                    }
                }
            } finally {
                image.close()
            }
        }, cameraHandler)
        imageReader = reader

        try {
            manager.openCamera(backId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createPreviewSession(camera, reader)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                }
            }, cameraHandler)
        } catch (e: Exception) {
            Toast.makeText(this, "Camera error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    @Suppress("DEPRECATION")
    private fun createPreviewSession(camera: CameraDevice, reader: ImageReader) {
        val previewSurface = surfaceView.holder.surface
        val surfaces = listOf(previewSurface, reader.surface)
        try {
            val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                addTarget(reader.surface)
            }
            camera.createCaptureSession(
                surfaces,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null) return
                        captureSession = session
                        try {
                            session.setRepeatingRequest(reqBuilder.build(), null, cameraHandler)
                        } catch (_: Exception) {
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) = Unit
                },
                cameraHandler
            )
        } catch (_: Exception) {
        }
    }

    private fun choosePreviewSize(map: StreamConfigurationMap?, sensorOrientation: Int): Size {
        val sizes = map?.getOutputSizes(SurfaceHolder::class.java)?.toList().orEmpty()
        if (sizes.isEmpty()) return Size(1280, 720)
        val viewW = rootFrame.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val viewH = rootFrame.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val targetRatio = viewW.toDouble() / viewH.toDouble()
        val swapped = sensorOrientation == 90 || sensorOrientation == 270
        return sizes
            .filter { it.width <= 1920 && it.height <= 1920 }
            .minByOrNull { s ->
                val effW = if (swapped) s.height else s.width
                val effH = if (swapped) s.width else s.height
                val ratioDiff = kotlin.math.abs((effW.toDouble() / effH.toDouble()) - targetRatio)
                ratioDiff - (effW * effH) * 1e-9
            } ?: Size(1280, 720)
    }

    private fun applyPreviewAspectRatio(camW: Int, camH: Int, sensorOrientation: Int) {
        val viewW = rootFrame.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val viewH = rootFrame.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val swapped = sensorOrientation == 90 || sensorOrientation == 270
        val effW = (if (swapped) camH else camW).toDouble()
        val effH = (if (swapped) camW else camH).toDouble()
        if (effW <= 0.0 || effH <= 0.0) return

        // Center-crop: scale up so preview fills screen without any stretching
        val scale = maxOf(viewW / effW, viewH / effH)
        val lp = FrameLayout.LayoutParams(
            (effW * scale).toInt(),
            (effH * scale).toInt(),
            Gravity.CENTER
        )
        surfaceView.layoutParams = lp
        surfaceView.holder.setFixedSize(camW, camH)
    }

    private fun closeCamera() {
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null
        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null
    }

    companion object {
        private const val REQ_CAMERA = 301
        const val EXTRA_QR_TEXT = "extra_qr_text"
    }
}
