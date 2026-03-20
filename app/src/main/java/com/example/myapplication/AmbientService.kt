package com.example.myapplication

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import androidx.core.app.NotificationCompat
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.math.min

class AmbientService : Service() {

    companion object {
        const val CHANNEL_ID = "ambient_channel"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"

        // ── LED layout ──────────────────────────────
        const val LEDS_LEFT   = 10
        const val LEDS_TOP    = 18
        const val LEDS_RIGHT  = 10
        const val LEDS_BOTTOM = 18
        const val TOTAL_LEDS  = LEDS_LEFT + LEDS_TOP + LEDS_RIGHT + LEDS_BOTTOM  // 56

        // ── Network ─────────────────────────────────
        var ESP_IP   = "192.168.1.42"
        const val ESP_PORT = 4210

        // ── Capture resolution ───────────────────────
        const val CAP_W = 192
        const val CAP_H = 108

        // ── Tuning ───────────────────────────────────
        const val SATURATION_BOOST = 1.5f
        const val SMOOTHING = 0.35f
        const val TARGET_FPS = 30
    }

    private lateinit var mediaProjectionManager: MediaProjectionManager
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var udpSocket: DatagramSocket? = null
    private val prevColors = Array(TOTAL_LEDS) { Triple(0f, 0f, 0f) }
    private var lastFrameTime = 0L

    override fun onCreate() {
        super.onCreate()
        mediaProjectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        createNotificationChannel()
        startForeground(1, buildNotification())
        udpSocket = DatagramSocket()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: return START_NOT_STICKY
        val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
            ?: return START_NOT_STICKY
        mediaProjection = mediaProjectionManager.getMediaProjection(resultCode, data)
        startCapture()
        return START_STICKY
    }

    private fun startCapture() {
        captureThread = HandlerThread("CaptureThread").also { it.start() }
        captureHandler = Handler(captureThread!!.looper)
        imageReader = ImageReader.newInstance(CAP_W, CAP_H, PixelFormat.RGBA_8888, 2)
        imageReader!!.setOnImageAvailableListener({ reader ->
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrameTime < (1000 / TARGET_FPS)) {
                reader.acquireLatestImage()?.close()
                return@setOnImageAvailableListener
            }
            lastFrameTime = now
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val bmp = Bitmap.createBitmap(CAP_W, CAP_H, Bitmap.Config.ARGB_8888)
                if (rowStride == CAP_W * pixelStride) {
                    bmp.copyPixelsFromBuffer(buffer)
                } else {
                    val rowBytes = CAP_W * pixelStride
                    val rowBuffer = ByteArray(rowStride)
                    val bmpBuffer = ByteArray(CAP_W * CAP_H * 4)
                    repeat(CAP_H) { row ->
                        buffer.position(row * rowStride)
                        buffer.get(rowBuffer, 0, rowBytes)
                        System.arraycopy(rowBuffer, 0, bmpBuffer, row * rowBytes, rowBytes)
                    }
                    bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(bmpBuffer))
                }
                processAndSend(bmp)
                bmp.recycle()
            } finally {
                image.close()
            }
        }, captureHandler)

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "AmbientCapture", CAP_W, CAP_H,
            resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface, null, captureHandler
        )
    }

    private fun processAndSend(bmp: Bitmap) {
        val colors = sampleAllEdges(bmp)
        val smoothed = smooth(colors)
        sendUdp(smoothed)
    }

    // ── Edge sampling ─────────────────────────────────────────────────────────

    private fun sampleAllEdges(bmp: Bitmap): Array<Triple<Float, Float, Float>> {
        val result = arrayOfNulls<Triple<Float, Float, Float>>(TOTAL_LEDS)
        val w = bmp.width; val h = bmp.height
        val depth = 8

        // Left: bottom → top (0–9)
        for (i in 0 until LEDS_LEFT) {
            val y1 = h - ((i + 1) * h / LEDS_LEFT)
            val y2 = h - (i * h / LEDS_LEFT)
            result[i] = avgRegion(bmp, 0, y1, depth, y2)
        }
        // Top: left → right (10–27)
        for (i in 0 until LEDS_TOP) {
            val x1 = i * w / LEDS_TOP
            val x2 = (i + 1) * w / LEDS_TOP
            result[LEDS_LEFT + i] = avgRegion(bmp, x1, 0, x2, depth)
        }
        // Right: top → bottom (28–37)
        for (i in 0 until LEDS_RIGHT) {
            val y1 = i * h / LEDS_RIGHT
            val y2 = (i + 1) * h / LEDS_RIGHT
            result[LEDS_LEFT + LEDS_TOP + i] = avgRegion(bmp, w - depth, y1, w, y2)
        }
        // Bottom: right → left (38–55)
        for (i in 0 until LEDS_BOTTOM) {
            val x1 = w - ((i + 1) * w / LEDS_BOTTOM)
            val x2 = w - (i * w / LEDS_BOTTOM)
            result[LEDS_LEFT + LEDS_TOP + LEDS_RIGHT + i] = avgRegion(bmp, x1, h - depth, x2, h)
        }

        @Suppress("UNCHECKED_CAST")
        return result as Array<Triple<Float, Float, Float>>
    }

    private fun avgRegion(bmp: Bitmap, x1: Int, y1: Int, x2: Int, y2: Int): Triple<Float, Float, Float> {
        var r = 0f; var g = 0f; var b = 0f; var count = 0
        val sx = maxOf(1, (x2 - x1) / 6)
        val sy = maxOf(1, (y2 - y1) / 6)
        var x = x1; while (x < x2) {
            var y = y1; while (y < y2) {
                val px = bmp.getPixel(min(x, bmp.width - 1), min(y, bmp.height - 1))
                r += Color.red(px); g += Color.green(px); b += Color.blue(px)
                count++
                y += sy
            }
            x += sx
        }
        if (count == 0) return Triple(0f, 0f, 0f)
        return boostSaturation(r / count, g / count, b / count)
    }

    private fun boostSaturation(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
        val hsv = FloatArray(3)
        Color.RGBToHSV(r.toInt(), g.toInt(), b.toInt(), hsv)
        hsv[1] = (hsv[1] * SATURATION_BOOST).coerceIn(0f, 1f)
        val boosted = Color.HSVToColor(hsv)
        return Triple(
            Color.red(boosted).toFloat(),
            Color.green(boosted).toFloat(),
            Color.blue(boosted).toFloat()
        )
    }

    // ── Temporal smoothing ────────────────────────────────────────────────────

    private fun smooth(current: Array<Triple<Float, Float, Float>>): Array<Triple<Float, Float, Float>> {
        return Array(TOTAL_LEDS) { i ->
            val (cr, cg, cb) = current[i]
            val (pr, pg, pb) = prevColors[i]
            val nr = pr * SMOOTHING + cr * (1 - SMOOTHING)
            val ng = pg * SMOOTHING + cg * (1 - SMOOTHING)
            val nb = pb * SMOOTHING + cb * (1 - SMOOTHING)
            prevColors[i] = Triple(nr, ng, nb)
            Triple(nr, ng, nb)
        }
    }

    // ── UDP send ──────────────────────────────────────────────────────────────

    private fun sendUdp(colors: Array<Triple<Float, Float, Float>>) {
        try {
            val buf = ByteArray(2 + TOTAL_LEDS * 3)
            buf[0] = 0x02   // DRGB protocol header
            buf[1] = 0x01   // timeout 1s
            colors.forEachIndexed { i, (r, g, b) ->
                buf[2 + i * 3]     = r.toInt().coerceIn(0, 255).toByte()
                buf[2 + i * 3 + 1] = g.toInt().coerceIn(0, 255).toByte()
                buf[2 + i * 3 + 2] = b.toInt().coerceIn(0, 255).toByte()
            }
            val address = InetAddress.getByName(ESP_IP)
            udpSocket?.send(DatagramPacket(buf, buf.size, address, ESP_PORT))
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // ── Notification ──────────────────────────────────────────────────────────

    private fun createNotificationChannel() {
        val channel = NotificationChannel(CHANNEL_ID, "Ambient Light", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle("Ambient Light running")
        .setContentText("Syncing LEDs with screen")
        .setSmallIcon(android.R.drawable.ic_menu_compass)
        .build()

    override fun onDestroy() {
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        captureThread?.quitSafely()
        udpSocket?.close()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null
}
