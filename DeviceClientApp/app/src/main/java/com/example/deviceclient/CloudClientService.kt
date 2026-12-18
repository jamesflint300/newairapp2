package com.example.deviceclient

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CloudClientService : LifecycleService() {

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var serverBaseUrl: String = DEFAULT_SERVER_URL
    private var isServiceActive = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val reconnectRunnable = Runnable { connectWebSocket() }

    @Volatile private var sendScreen = false
    @Volatile private var sendCamera = false
    @Volatile private var sendMic = false

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var screenThread: HandlerThread? = null
    private var lastScreenSent = 0L

    private var cameraProvider: ProcessCameraProvider? = null
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var lastCamSent = 0L

    private var audioThread: Thread? = null
    private lateinit var sharedDir: File

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            stopAll()
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }
        val hasProjection = (resultCode == Activity.RESULT_OK && data != null)

        createNotificationChannel()
        val notification = buildNotification("সার্ভারের সাথে সংযোগ স্থাপন হচ্ছে...")
        startForegroundSafely(notification, hasProjection)

        sharedDir = File(getExternalFilesDir(null), "SharedFiles").apply { if (!exists()) mkdirs() }
        serverBaseUrl = intent?.getStringExtra(EXTRA_SERVER_URL)?.takeIf { it.isNotBlank() } ?: DEFAULT_SERVER_URL
        isServiceActive = true

        if (hasProjection && data != null) {
            setupScreenCapture(resultCode, data)
        }

        connectWebSocket()
        return START_STICKY
    }

    private fun startForegroundSafely(notification: Notification, hasProjection: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var fgType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            if (hasProjection) {
                fgType = fgType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    fgType = fgType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                }
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    fgType = fgType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
            }
            try {
                startForeground(NOTIF_ID, notification, fgType)
            } catch (_: Exception) {
                try {
                    startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } catch (_: Exception) {
                    startForeground(NOTIF_ID, notification)
                }
            }
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AirControl Client")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification(text))
        } catch (_: Exception) {}
    }

    private fun broadcastStatus(state: String, msg: String) {
        isConnected = (state == "CONNECTED")
        val intent = Intent(ACTION_STATUS).apply {
            setPackage(packageName)
            putExtra("state", state)
            putExtra("msg", msg)
        }
        sendBroadcast(intent)
    }

    private fun connectWebSocket() {
        if (!isServiceActive) return
        mainHandler.removeCallbacks(reconnectRunnable)
        try { webSocket?.cancel() } catch (_: Exception) {}

        broadcastStatus("CONNECTING", "ক্লাউড সার্ভারের সাথে সংযুক্ত হচ্ছে...")

        val wsBase = serverBaseUrl.trim().trimEnd('/')
            .replace("https://", "wss://")
            .replace("http://", "ws://")

        @SuppressLint("HardwareIds")
        val deviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "dev_${Build.MODEL}"
        val model = URLEncoder.encode("${Build.MANUFACTURER} ${Build.MODEL}", "UTF-8")
        val androidVer = URLEncoder.encode(Build.VERSION.RELEASE ?: "", "UTF-8")

        val wsUrl = "$wsBase/ws?role=client&id=$deviceId&model=$model&android=$androidVer"
        val request = Request.Builder().url(wsUrl).build()

        webSocket = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                updateNotification("অনলাইন • কন্ট্রোলারের সাথে যুক্ত আছে")
                broadcastStatus("CONNECTED", "সার্ভারের সাথে সংযুক্ত আছে! কন্ট্রোলার অ্যাপ থেকে এখন এই ডিভাইসটি দেখা ও কন্ট্রোল করা যাবে।")
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleCommand(text)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                updateNotification("পুনরায় কানেক্ট করার চেষ্টা চলছে...")
                broadcastStatus("CONNECTING", "সার্ভার জাগছে বা নেটওয়ার্ক পুনরায় সংযোগ হচ্ছে... অনুগ্রহ করে অপেক্ষা করুন।")
                scheduleReconnect()
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                updateNotification("পুনরায় কানেক্ট হচ্ছে...")
                broadcastStatus("CONNECTING", "কানেকশন বিচ্ছিন্ন হয়েছে, পুনরায় যুক্ত হচ্ছে...")
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (!isServiceActive) return
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, 4000)
    }

    private fun handleCommand(jsonStr: String) {
        try {
            val obj = JSONObject(jsonStr)
            if (obj.optString("type") != "cmd") return
            when (obj.optString("action")) {
                "start_screen" -> sendScreen = true
                "stop_screen" -> sendScreen = false
                "start_camera_back" -> {
                    sendCamera = true
                    mainHandler.post { startCamera(CameraSelector.DEFAULT_BACK_CAMERA) }
                }
                "start_camera_front" -> {
                    sendCamera = true
                    mainHandler.post { startCamera(CameraSelector.DEFAULT_FRONT_CAMERA) }
                }
                "stop_camera" -> {
                    sendCamera = false
                    mainHandler.post { cameraProvider?.unbindAll() }
                }
                "start_mic" -> startMicStream()
                "stop_mic" -> sendMic = false
                "stop_all" -> {
                    sendScreen = false
                    sendCamera = false
                    sendMic = false
                    mainHandler.post { cameraProvider?.unbindAll() }
                }
                "list_files" -> sendFileList()
                "get_file" -> sendFileData(obj.optString("name"))
                "upload_file" -> saveUploadedFile(obj.optString("name"), obj.optString("data"))
            }
        } catch (_: Exception) {}
    }

    private fun setupScreenCapture(resultCode: Int, data: Intent) {
        try {
            virtualDisplay?.release()
            imageReader?.close()
            mediaProjection?.stop()
            screenThread?.quitSafely()

            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = mpm.getMediaProjection(resultCode, data) ?: return

            screenThread = HandlerThread("CloudScreenThread").apply { start() }
            val handler = Handler(screenThread!!.looper)

            mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    sendScreen = false
                    virtualDisplay?.release()
                    imageReader?.close()
                }
            }, handler)

            val metrics = resources.displayMetrics
            val width = (metrics.widthPixels / 2).coerceAtLeast(360)
            val height = (metrics.heightPixels / 2).coerceAtLeast(640)

            imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            imageReader?.setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val now = System.currentTimeMillis()
                    if (!sendScreen || now - lastScreenSent < 180) return@setOnImageAvailableListener
                    lastScreenSent = now

                    val plane = image.planes[0]
                    val rowPadding = plane.rowStride - plane.pixelStride * width
                    val bmp = Bitmap.createBitmap(width + rowPadding / plane.pixelStride, height, Bitmap.Config.ARGB_8888)
                    bmp.copyPixelsFromBuffer(plane.buffer)
                    val cropped = Bitmap.createBitmap(bmp, 0, 0, width, height)
                    bmp.recycle()

                    val baos = ByteArrayOutputStream()
                    cropped.compress(Bitmap.CompressFormat.JPEG, 50, baos)
                    cropped.recycle()

                    val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                    sendJson(JSONObject().put("type", "screen_frame").put("data", b64))
                } catch (_: Exception) {
                } finally {
                    image.close()
                }
            }, handler)

            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "CloudScreen", width, height, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, imageReader?.surface, null, handler
            )
        } catch (_: Exception) {}
    }

    private fun startCamera(selector: CameraSelector) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                cameraProvider = future.get()
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(cameraExecutor) { image ->
                    val now = System.currentTimeMillis()
                    if (sendCamera && now - lastCamSent >= 180) {
                        lastCamSent = now
                        imageProxyToJpeg(image)?.let { bytes ->
                            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                            sendJson(JSONObject().put("type", "camera_frame").put("data", b64))
                        }
                    }
                    image.close()
                }
                cameraProvider?.unbindAll()
                cameraProvider?.bindToLifecycle(this, selector, analysis)
            } catch (_: Exception) {}
        }, ContextCompat.getMainExecutor(this))
    }

    @SuppressLint("MissingPermission")
    private fun startMicStream() {
        if (sendMic) return
        sendMic = true
        audioThread = Thread {
            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3200)
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC, sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2
            )
            try {
                recorder.startRecording()
                val buf = ByteArray(3200)
                while (sendMic && isServiceActive) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read > 0) {
                        val b64 = Base64.encodeToString(buf, 0, read, Base64.NO_WRAP)
                        sendJson(JSONObject().put("type", "audio_chunk").put("data", b64))
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { recorder.stop(); recorder.release() } catch (_: Exception) {}
            }
        }.apply { start() }
    }

    private fun sendFileList() {
        val arr = JSONArray()
        sharedDir.listFiles()?.sortedByDescending { it.lastModified() }?.forEach { f ->
            arr.put(JSONObject().put("name", f.name).put("size", f.length()))
        }
        sendJson(JSONObject().put("type", "file_list").put("files", arr))
    }

    private fun sendFileData(name: String) {
        val file = File(sharedDir, File(name).name)
        if (!file.exists()) return
        if (file.length() > 15 * 1024 * 1024) {
            sendJson(JSONObject().put("type", "status").put("message", "ফাইলটি ১৫ MB এর চেয়ে বড়"))
            return
        }
        val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
        sendJson(JSONObject().put("type", "file_data").put("name", file.name).put("data", b64))
    }

    private fun saveUploadedFile(name: String, base64Data: String) {
        try {
            val bytes = Base64.decode(base64Data, Base64.DEFAULT)
            File(sharedDir, File(name).name).writeBytes(bytes)
            sendFileList()
        } catch (_: Exception) {}
    }

    private fun sendJson(obj: JSONObject) {
        webSocket?.send(obj.toString())
    }

    private fun imageProxyToJpeg(image: ImageProxy): ByteArray? {
        return try {
            val y = image.planes[0].buffer; val u = image.planes[1].buffer; val v = image.planes[2].buffer
            val nv21 = ByteArray(y.remaining() + u.remaining() + v.remaining())
            y.get(nv21, 0, y.remaining())
            v.get(nv21, y.capacity(), v.remaining())
            u.get(nv21, y.capacity() + v.remaining(), u.remaining())
            val yuv = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
            val out = ByteArrayOutputStream()
            yuv.compressToJpeg(Rect(0, 0, image.width, image.height), 45, out)
            out.toByteArray()
        } catch (_: Exception) { null }
    }

    private fun stopAll() {
        isServiceActive = false
        isConnected = false
        mainHandler.removeCallbacks(reconnectRunnable)
        sendScreen = false; sendCamera = false; sendMic = false
        try { webSocket?.close(1000, "Stopped") } catch (_: Exception) {}
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        screenThread?.quitSafely()
        mainHandler.post { cameraProvider?.unbindAll() }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAll()
        cameraExecutor.shutdown()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "AirControl Client Service", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    companion object {
        const val DEFAULT_SERVER_URL = "https://npm-install-bkhv.onrender.com"
        const val CHANNEL_ID = "cloud_client_channel"
        const val NOTIF_ID = 3001
        const val ACTION_STOP = "com.example.deviceclient.STOP_CLOUD"
        const val ACTION_STATUS = "com.example.deviceclient.STATUS_UPDATE"
        const val EXTRA_SERVER_URL = "server_url"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        @Volatile var isConnected: Boolean = false
    }
}
