package com.ramnotes.ram_notes

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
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
import android.view.Surface
import android.view.TextureView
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

    private lateinit var squareBox: FrameLayout
    private lateinit var textureView: TextureView
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null
    @Volatile
    private var cameraClosing: Boolean = false

    private val qrReader = QRCodeReader()
    private val found = AtomicBoolean(false)
    private var lastDecodeMs = 0L
    private var textureReady = false
    private var previewSize = Size(1280, 720)
    private var sensorOrientation = 90

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        val dp = resources.displayMetrics.density
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val squareSide = (minOf(screenW, screenH) - (48 * dp).toInt()).coerceAtLeast((220 * dp).toInt())

        squareBox = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.BLACK)
                cornerRadius = 16 * dp
            }
            clipToOutline = true
            clipChildren = true
        }

        textureView = TextureView(this)
        val borderOverlay = View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke((2 * dp).toInt(), 0xCCFFFFFF.toInt())
                cornerRadius = 16 * dp
            }
        }

        squareBox.addView(
            textureView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        squareBox.addView(
            borderOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val hintTv = TextView(this).apply {
            text = "Align Laptop Sync QR inside the square"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            val pad = (18 * dp).toInt()
            setPadding(pad, pad, pad, pad)
        }

        root.addView(squareBox, FrameLayout.LayoutParams(squareSide, squareSide, Gravity.CENTER))
        root.addView(
            hintTv,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )
        setContentView(root)

        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                textureReady = true
                ensurePermissionAndOpenCamera()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                applySquareCenterCropTransform(width, height)
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                textureReady = false
                closeCamera()
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
    }

    override fun onResume() {
        super.onResume()
        cameraClosing = false
        startBackgroundThread()
        if (textureReady) {
            ensurePermissionAndOpenCamera()
        }
    }

    override fun onPause() {
        cameraClosing = true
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
                if (textureReady) openCamera()
            } else {
                Toast.makeText(this, "Camera permission is required to scan QR", Toast.LENGTH_SHORT).show()
                setResult(RESULT_CANCELED)
                finish()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (cameraDevice != null || !textureReady) return
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val backId = manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: manager.cameraIdList.firstOrNull() ?: return

        val characteristics = manager.getCameraCharacteristics(backId)
        sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val streamMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        previewSize = chooseSquareFriendlyPreviewSize(streamMap)

        runOnUiThread {
            val w = textureView.width
            val h = textureView.height
            if (w > 0 && h > 0) {
                applySquareCenterCropTransform(w, h)
            }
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

                // Crop center square matching the on-screen square capture box
                val cropSide = minOf(w, h)
                val left = (w - cropSide) / 2
                val top = (h - cropSide) / 2
                val source = PlanarYUVLuminanceSource(yBytes, w, h, left, top, cropSide, cropSide, false)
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
                    if (cameraClosing) {
                        camera.close()
                        return
                    }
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
        if (cameraClosing) return
        val st = textureView.surfaceTexture ?: return
        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        previewSurface?.release()
        val surf = Surface(st)
        previewSurface = surf
        val surfaces = listOf(surf, reader.surface)
        try {
            val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surf)
                addTarget(reader.surface)
            }
            camera.createCaptureSession(
                surfaces,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice == null || cameraClosing) {
                            try { session.close() } catch (_: Exception) {}
                            return
                        }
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

    private fun chooseSquareFriendlyPreviewSize(map: StreamConfigurationMap?): Size {
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        if (sizes.isEmpty()) return Size(1280, 720)
        return sizes
            .filter { it.width in 480..1920 && it.height in 480..1920 }
            .minByOrNull { s ->
                val ratioDiff = kotlin.math.abs((s.width.toDouble() / s.height.toDouble()) - 1.0)
                ratioDiff - (s.width * s.height) * 1e-9
            } ?: Size(1280, 720)
    }

    /**
     * Undo TextureView's default stretch-to-fill by scaling uniformly (center-crop)
     * so the camera feed inside the square box has 1:1 true aspect ratio.
     */
    private fun applySquareCenterCropTransform(viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val swapped = sensorOrientation == 90 || sensorOrientation == 270
        val bufW = (if (swapped) previewSize.height else previewSize.width).toFloat()
        val bufH = (if (swapped) previewSize.width else previewSize.height).toFloat()
        if (bufW <= 0f || bufH <= 0f) return

        val viewW = viewWidth.toFloat()
        val viewH = viewHeight.toFloat()

        // TextureView stretches bufW x bufH into viewW x viewH.
        // Scale X and Y to restore true aspect ratio with center-crop.
        val scaleX: Float
        val scaleY: Float
        if (bufW / bufH > viewW / viewH) {
            scaleX = (bufW / bufH) / (viewW / viewH)
            scaleY = 1f
        } else {
            scaleX = 1f
            scaleY = (viewW / viewH) / (bufW / bufH)
        }

        val matrix = Matrix()
        matrix.setScale(scaleX, scaleY, viewW / 2f, viewH / 2f)
        textureView.setTransform(matrix)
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
            previewSurface?.release()
        } catch (_: Exception) {
        }
        previewSurface = null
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
