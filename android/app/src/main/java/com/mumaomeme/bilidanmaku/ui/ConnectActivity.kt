package com.mumaomeme.bilidanmaku.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.hardware.camera2.*
import android.media.ImageReader
import android.os.*
import android.view.*
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import com.mumaomeme.bilidanmaku.R
import com.mumaomeme.bilidanmaku.core.Computer
import com.mumaomeme.bilidanmaku.service.LanConnectService
import kotlinx.coroutines.launch

internal object ScanDecoder {
    fun copyYPlane(buffer: java.nio.ByteBuffer, rowStride: Int, width: Int, height: Int): ByteArray? {
        if (width <= 0 || height <= 0 || rowStride < width) return null
        val needed = (height - 1) * rowStride + width
        if (buffer.remaining() < needed) return null
        if (rowStride == width) {
            return ByteArray(width * height).also { buffer.get(it, 0, width * height) }
        }
        val packed = ByteArray(width * height)
        val base = buffer.position()
        for (row in 0 until height) {
            buffer.position(base + row * rowStride)
            buffer.get(packed, row * width, width)
        }
        return packed
    }

    fun decode(y: ByteArray, stride: Int, height: Int, width: Int): String? {
        val source = PlanarYUVLuminanceSource(y, stride, height, 0, 0, width, height, false)
        return try {
            MultiFormatReader().decode(
                BinaryBitmap(HybridBinarizer(source)),
                mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)),
            ).text
        } catch (_: ReaderException) { null }
    }
}

class ConnectActivity : AppCompatActivity(), TextureView.SurfaceTextureListener {
    private lateinit var preview: TextureView
    private lateinit var light: Button
    private lateinit var toggle: Button
    private lateinit var action: Button
    private lateinit var status: TextView
    private lateinit var address: EditText
    private lateinit var code: EditText
    private var manual = false
    private var resumed = false
    private var asking = false
    private var submitting = false
    private var torch = false
    private var generation = 0
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var builder: CaptureRequest.Builder? = null
    private var surface: Surface? = null
    private var reader: ImageReader? = null
    private var decoder: HandlerThread? = null
    private val main = Handler(Looper.getMainLooper())
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        asking = false
        if (!it) fallback("未授权相机，可手动配对") else openCamera()
    }
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val active get() = LanConnectService.active || submitting

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.sheet_lan_relay)
        preview = findViewById(R.id.scanPreview)
        light = findViewById(R.id.scanLight)
        toggle = findViewById(R.id.changeMode)
        action = findViewById(R.id.connectAction)
        status = findViewById(R.id.relayDetail)
        address = findViewById(R.id.computerAddress)
        code = findViewById(R.id.computerCode)
        preview.surfaceTextureListener = this
        manual = savedInstanceState?.getBoolean("manual") ?: false
        findViewById<View>(R.id.closeScan).setOnClickListener { finish() }
        toggle.setOnClickListener {
            manual = !manual
            render()
        }
        light.setOnClickListener {
            torch = !torch
            updateFlash()
        }
        action.setOnClickListener {
            if (active) {
                startService(Intent(this,LanConnectService::class.java).setAction(LanConnectService.STOP))
            } else submit("bili-connect://"+address.text.trim()+"?code="+code.text.trim())
        }
        if (!LanConnectService.active && savedInstanceState == null) {
            LanConnectService.status.value = ""
        }
        var seenInitial = false
        lifecycleScope.launch {
            LanConnectService.status.collect { message ->
                val wasSubmitting = submitting
                submitting = false
                if (seenInitial) {
                    if (message.isNotBlank() && !active && message != "连接已断开" && wasSubmitting) {
                        manual = true
                    }
                } else {
                    seenInitial = true
                }
                render()
                if (message.startsWith("已连接") && Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                    savedInstanceState == null) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("manual",manual)
        super.onSaveInstanceState(outState)
    }

    private fun render() {
        val single = if (LanConnectService.active) LanConnectService.status.value.endsWith("单场")
            else intent.hasExtra(LanConnectService.SINGLE_XML)
        findViewById<TextView>(R.id.shareScope).text = when {
            active -> "仅与可信电脑共享，离开本页后仍可传输。"
            single -> "请扫描可信电脑的二维码。仅共享本场及关联文件。"
            else -> "电脑打开「连接手机」，扫描二维码。仅连接可信电脑，将共享全部录播与片段。"
        }
        val scan = !active && !manual
        findViewById<View>(R.id.scanFrame).isVisible = scan
        light.isVisible = scan
        toggle.isVisible = !active
        toggle.text = if (manual) "使用相机扫码" else "手动输入电脑地址与 6 位码"
        findViewById<View>(R.id.manualForm).isVisible = manual && !active
        action.isVisible = !scan
        action.text = if (active) "断开连接" else "连接电脑"
        status.text = when {
            submitting -> "正在连接电脑…"
            active -> LanConnectService.status.value+"\n后台共享中 · 空闲 30 分钟后自动断开"
            manual -> LanConnectService.status.value.ifBlank { "手动配对" }
            else -> "等待扫描 · 请使用同一局域网"
        }
        if (!scan) releaseCamera() else openCamera()
    }

    private fun fallback(reason: String) {
        if (active) return
        manual = true
        render()
        status.text = reason
    }

    private fun submit(link: String) {
        if (active) return
        if (runCatching { Computer.parse(link) }.isFailure) {
            status.text = if (manual) "请核对电脑 IP、端口和 6 位配对码" else "请扫描电脑「连接手机」页面的二维码"
            return
        }
        submitting = true
        render()
        runCatching {
            startForegroundService(Intent(this, LanConnectService::class.java).putExtra("link", link)
                .putExtra(LanConnectService.SINGLE_XML, intent.getStringExtra(LanConnectService.SINGLE_XML)))
        }.onFailure {
            submitting = false
            fallback("启动连接失败，请返回后重试")
        }
    }

    override fun onResume() { super.onResume(); resumed = true; openCamera() }
    override fun onPause() { resumed = false; releaseCamera(); super.onPause() }
    override fun onSurfaceTextureAvailable(s: SurfaceTexture,w: Int,h: Int) = openCamera()
    override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean { releaseCamera(); return true }
    override fun onSurfaceTextureSizeChanged(s: SurfaceTexture,w: Int,h: Int) { releaseCamera(); openCamera() }
    override fun onSurfaceTextureUpdated(s: SurfaceTexture) = Unit

    private fun releaseCamera() {
        generation++
        runCatching { session?.close() }
        runCatching { camera?.close() }
        // Do not invalidate a native plane buffer while the decoder is copying it.
        val frames = reader
        val worker = decoder
        runCatching { frames?.setOnImageAvailableListener(null,null) }
        if (worker==null || !Handler(worker.looper).post { runCatching { frames?.close() } }) {
            runCatching { frames?.close() }
        }
        runCatching { surface?.release() }
        worker?.quitSafely()
        decoder = null
        builder = null
        session = null
        camera = null
        reader = null
        surface = null
        torch = false
        light.isEnabled = false
        light.text = "打开手电筒"
    }

    private fun updateFlash() {
        try {
            val request = builder ?: return
            request.set(CaptureRequest.FLASH_MODE,if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            session?.setRepeatingRequest(request.build(),null,main)
            light.text = if (torch) "关闭手电筒" else "打开手电筒"
        } catch (_: Exception) { fallback("预览不可用，请手动配对") }
    }

    @Suppress("DEPRECATION")
    private fun openCamera() {
        if (!resumed || active || manual || decoder!=null || asking) return
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            fallback("无可用相机，请手动配对")
            return
        }
        if (checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED) {
            asking = true
            permission.launch(Manifest.permission.CAMERA)
            return
        }
        val texture = preview.surfaceTexture ?: return
        val ticket = ++generation
        fun failed() { if (ticket==generation) fallback("相机不可用，可手动配对") }
        try {
            val manager = requireNotNull(getSystemService(CameraManager::class.java))
            val id = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING)==CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.first()
            val info = manager.getCameraCharacteristics(id)
            val map = requireNotNull(info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP))
            val sizes = map.getOutputSizes(SurfaceTexture::class.java).toSet()
            val size = map.getOutputSizes(ImageFormat.YUV_420_888).filter { it in sizes }
                .minByOrNull { kotlin.math.abs(it.width-960)+kotlin.math.abs(it.height-720) } ?: error("size")
            val w = size.width
            val h = size.height
            texture.setDefaultBufferSize(w,h)
            val rotation = preview.display?.rotation ?: Surface.ROTATION_0
            val angle = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val viewW = preview.width.toFloat().coerceAtLeast(1f)
            val viewH = preview.height.toFloat().coerceAtLeast(1f)
            val swap = ((angle + rotation * 90) % 180) != 0
            val bufW = (if (swap) h else w).toFloat()
            val bufH = (if (swap) w else h).toFloat()
            val scale = maxOf(viewW / bufW, viewH / bufH)
            val cx = viewW / 2f
            val cy = viewH / 2f
            preview.setTransform(Matrix().apply {
                setScale((bufW * scale) / viewW, (bufH * scale) / viewH, cx, cy)
                postRotate(-90f * rotation, cx, cy)
            })
            val target = Surface(texture).also { surface = it }
            val worker = HandlerThread("qr-decode").apply { start() }.also { decoder = it }
            val frames = ImageReader.newInstance(w,h,ImageFormat.YUV_420_888,3).also { reader = it }
            var last = 0L
            frames.setOnImageAvailableListener({ src ->
                try {
                    src.acquireLatestImage()?.use { image ->
                        val now = SystemClock.elapsedRealtime()
                        if (now-last>=135) {
                            last = now
                            val plane = image.planes[0]
                            val packed = ScanDecoder.copyYPlane(plane.buffer, plane.rowStride, w, h)
                            val link = packed?.let { ScanDecoder.decode(it, w, h, w) }
                            if (link!=null) main.post { if (generation==ticket) submit(link) }
                        }
                    }
                } catch (_: RuntimeException) { /* A frame can be invalidated by onPause. */ }
            },Handler(worker.looper))
            val afModes = info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
            val bestAf = when {
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO in afModes -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                CaptureRequest.CONTROL_AF_MODE_AUTO in afModes -> CaptureRequest.CONTROL_AF_MODE_AUTO
                else -> null
            }
            manager.openCamera(id,object : CameraDevice.StateCallback() {
                override fun onDisconnected(device: CameraDevice) { device.close(); failed() }
                override fun onError(device: CameraDevice,error: Int) { device.close(); failed() }
                override fun onOpened(device: CameraDevice) {
                    if (generation!=ticket) { device.close(); return }
                    camera = device
                    try {
                        val outputs = listOf(target,frames.surface)
                        builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            outputs.forEach { addTarget(it) }
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            if (bestAf != null) set(CaptureRequest.CONTROL_AF_MODE, bestAf)
                        }
                        device.createCaptureSession(outputs,object : CameraCaptureSession.StateCallback() {
                            override fun onConfigureFailed(s: CameraCaptureSession) { s.close(); failed() }
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (generation!=ticket) { s.close(); return }
                                session = s
                                light.isEnabled = info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)==true
                                updateFlash()
                            }
                        },main)
                    } catch (_: Exception) { failed() }
                }
            },main)
        } catch (_: Exception) { failed() }
    }
}
