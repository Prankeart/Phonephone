package com.example.lancam

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

class MainActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var remoteView: ImageView
    private lateinit var statusText: TextView
    private lateinit var addressInput: EditText
    private lateinit var cameraExecutor: ExecutorService
    private var imageCapture: ImageCapture? = null
    private var server: CameraServer? = null
    @Volatile private var pollThread: Thread? = null

    private val latestFrame = AtomicReference<ByteArray?>(null)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (hasPermission(Manifest.permission.CAMERA)) startCamera()
            else statusText.text = "Kamera izni gerekli."
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cameraExecutor = Executors.newSingleThreadExecutor()
        buildUi()

        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (needed.all { hasPermission(it) }) {
            startCamera()
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun hasPermission(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 16)
        }

        statusText = TextView(this).apply {
            text = "Aynı Wi-Fi ağına bağlanın."
            textSize = 16f
        }
        root.addView(statusText)

        previewView = PreviewView(this)
        root.addView(
            previewView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(260)
            )
        )

        val startButton = Button(this).apply {
            text = "Paylaşımı başlat"
            setOnClickListener { startSharing() }
        }
        root.addView(startButton)

        addressInput = EditText(this).apply {
            hint = "Paylaşan cihazın IP adresi (örn. 192.168.1.20)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT
        }
        root.addView(addressInput)

        val connectButton = Button(this).apply {
            text = "Bağlan ve canlı görüntüyü izle"
            setOnClickListener {
                val host = addressInput.text.toString().trim()
                if (host.isNotBlank()) {
                    statusText.text = "Bağlanılıyor: $host"
                    pollFrames(host)
                } else {
                    statusText.text = "Önce paylaşan cihazın IP adresini yazın."
                }
            }
        }
        root.addView(connectButton)

        val photoButton = Button(this).apply {
            text = "Fotoğraf çek ve bağlı cihaza gönder"
            setOnClickListener { takeAndSendPhoto() }
        }
        root.addView(photoButton)

        remoteView = ImageView(this).apply {
            adjustViewBounds = true
            contentDescription = "Bağlı cihazın canlı kamera görüntüsü"
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        root.addView(
            remoteView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(260)
            )
        )

        val scroll = android.widget.ScrollView(this).apply {
            fitsSystemWindows = true
            addView(root)
        }
        setContentView(scroll)
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .build()

            try {
                provider.unbindAll()
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageCapture
                )
                previewView.post { captureFrames() }
            } catch (e: Exception) {
                statusText.text = "Kamera açılamadı: ${e.localizedMessage}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun captureFrames() {
        if (isFinishing) return
        previewView.bitmap?.let { bitmap ->
            latestFrame.set(bitmapToJpeg(bitmap, 55))
        }
        previewView.postDelayed({ captureFrames() }, 500)
    }

    private fun startSharing() {
        try {
            if (server == null) {
                server = CameraServer(latestFrame, ::saveImage).apply { start() }
            }
            val ip = wifiIpAddress()
            statusText.text = if (ip != null) {
                "Paylaşım açık. Diğer cihazda şu IP'yi girin: $ip"
            } else {
                "Paylaşım açık. Wi-Fi IP adresi alınamadı."
            }
        } catch (e: Exception) {
            statusText.text = "Sunucu başlatılamadı: ${e.localizedMessage}"
        }
    }

    private fun takeAndSendPhoto() {
        val capture = imageCapture ?: run {
            statusText.text = "Kamera henüz hazır değil."
            return
        }

        capture.takePicture(
            cameraExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: androidx.camera.core.ImageProxy) {
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    val rotation = image.imageInfo.rotationDegrees
                    image.close()

                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bitmap == null) {
                        runOnUiThread { statusText.text = "Fotoğraf okunamadı." }
                        return
                    }

                    val matrix = android.graphics.Matrix().apply { postRotate(rotation.toFloat()) }
                    val upright = Bitmap.createBitmap(
                        bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true
                    )
                    val jpeg = bitmapToJpeg(upright, 90)
                    val saved = saveImage(jpeg)

                    val host = addressInput.text.toString().trim()
                    if (host.isBlank()) {
                        runOnUiThread {
                            statusText.text = if (saved) "Fotoğraf bu cihaza kaydedildi. Göndermek için diğer cihazın IP'sini girin."
                                else "Fotoğraf kaydedilemedi."
                        }
                        return
                    }
                    cameraExecutor.execute {
                        val sent = postPhoto(host, jpeg)
                        runOnUiThread {
                            statusText.text = if (sent) {
                                "Fotoğraf bu cihaza ve bağlı cihaza kaydedildi."
                            } else {
                                "Bu cihaza kaydedildi; diğer cihaza gönderilemedi."
                            }
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    runOnUiThread {
                        statusText.text = "Fotoğraf çekilemedi: ${exception.message}"
                    }
                }
            }
        )
    }

    private fun pollFrames(host: String) {
        pollThread?.interrupt()
        val thread = Thread {
            val current = Thread.currentThread()
            while (pollThread === current && !isFinishing) {
                try {
                    val connection = URL("http://$host:8080/frame")
                        .openConnection() as HttpURLConnection
                    connection.connectTimeout = 1500
                    connection.readTimeout = 1500
                    connection.connect()
                    val bytes = connection.inputStream.use { it.readBytes() }
                    connection.disconnect()

                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bitmap != null) {
                        runOnUiThread {
                            remoteView.setImageBitmap(bitmap)
                            statusText.text = "Canlı görüntü bağlı: $host"
                        }
                    }
                } catch (_: Exception) {
                    runOnUiThread { statusText.text = "Görüntü alınamadı; IP ve Wi-Fi bağlantısını kontrol edin." }
                }
                try {
                    Thread.sleep(500)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
        pollThread = thread
        thread.start()
    }

    private fun postPhoto(host: String, bytes: ByteArray): Boolean {
        return try {
            val connection = URL("http://$host:8080/photo")
                .openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.connectTimeout = 4000
            connection.readTimeout = 4000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "image/jpeg")
            connection.outputStream.use { it.write(bytes) }
            val success = connection.responseCode in 200..299
            connection.disconnect()
            success
        } catch (_: Exception) {
            false
        }
    }

    private fun saveImage(bytes: ByteArray): Boolean {
        return try {
            val name = "LAN_CAM_${System.currentTimeMillis()}.jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/LAN Cam")
                }
            }
            val uri = contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                values
            ) ?: return false
            contentResolver.openOutputStream(uri)?.use { it.write(bytes); true } ?: false
        } catch (_: Exception) {
            runOnUiThread { statusText.text = "Fotoğraf hafızaya kaydedilemedi." }
            false
        }
    }

    private fun wifiIpAddress(): String? {
        return try {
            val wifiManager = applicationContext.getSystemService(WIFI_SERVICE)
                as android.net.wifi.WifiManager
            val ip = wifiManager.connectionInfo.ipAddress
            if (ip == 0) null else
                "${ip and 0xff}.${ip shr 8 and 0xff}.${ip shr 16 and 0xff}.${ip shr 24 and 0xff}"
        } catch (_: Exception) {
            null
        }
    }

    private fun bitmapToJpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)
        return output.toByteArray()
    }

    override fun onDestroy() {
        pollThread?.interrupt()
        pollThread = null
        try {
            server?.stop()
        } catch (_: Exception) {
        }
        cameraExecutor.shutdown()
        super.onDestroy()
    }

    private class CameraServer(
        private val frame: AtomicReference<ByteArray?>,
        private val saveReceivedImage: (ByteArray) -> Boolean
    ) : NanoHTTPD(8080) {
        override fun serve(session: IHTTPSession): Response {
            return when {
                session.method == Method.GET && session.uri == "/frame" -> {
                    val bytes = frame.get()
                    if (bytes == null) {
                        newFixedLengthResponse(
                            Response.Status.SERVICE_UNAVAILABLE,
                            "text/plain",
                            "Kamera görüntüsü hazır değil"
                        )
                    } else {
                        newFixedLengthResponse(
                            Response.Status.OK,
                            "image/jpeg",
                            bytes.inputStream(),
                            bytes.size.toLong()
                        )
                    }
                }

                session.method == Method.POST && session.uri == "/photo" -> {
                    try {
                        val length = session.headers["content-length"]?.toIntOrNull()
                        if (length == null || length !in 1..20_000_000) {
                            return newFixedLengthResponse(
                                Response.Status.BAD_REQUEST,
                                "text/plain",
                                "Fotoğraf verisi eksik"
                            )
                        }
                        val bytes = ByteArray(length)
                        java.io.DataInputStream(session.inputStream).readFully(bytes)
                        if (saveReceivedImage(bytes)) {
                            newFixedLengthResponse(Response.Status.OK, "text/plain", "OK")
                        } else {
                            newFixedLengthResponse(
                                Response.Status.INTERNAL_ERROR,
                                "text/plain",
                                "Fotoğraf kaydedilemedi"
                            )
                        }
                    } catch (_: Exception) {
                        newFixedLengthResponse(
                            Response.Status.INTERNAL_ERROR,
                            "text/plain",
                            "Fotoğraf kaydedilemedi"
                        )
                    }
                }

                else -> newFixedLengthResponse(
                    Response.Status.NOT_FOUND,
                    "text/plain",
                    "Not found"
                )
            }
        }
    }
}