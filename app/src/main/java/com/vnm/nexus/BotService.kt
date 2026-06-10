package com.vnm.nexus

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

class BotService : Service() {
    private val botToken = BuildConfig.BOT_TOKEN
    private val ownerId = BuildConfig.OWNER_ID

    private lateinit var mediaProjection: MediaProjection
    private lateinit var projectionManager: MediaProjectionManager
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val client = OkHttpClient()
    private var lastUpdateId = 0L
    private var isRunning = true

    override fun onCreate() {
        super.onCreate()
        projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannel()
        startForeground(
            1,
            NotificationCompat.Builder(this, "VNM_CHANNEL")
                .setContentTitle("VNM Nexus")
                .setContentText("Bot is active")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .build()
        )

        val data = intent?.getParcelableExtra<Intent>("RESULT_DATA")
        val resultCode = intent?.getIntExtra("RESULT_CODE", -1) ?: -1
        if (data != null && resultCode == Activity.RESULT_OK) {
            mediaProjection = projectionManager.getMediaProjection(resultCode, data)
            startTelegramListener()
        } else {
            stopSelf()
        }
        return START_STICKY
    }

    private fun startTelegramListener() {
        Thread {
            while (isRunning) {
                try {
                    getUpdates()?.forEach { update ->
                        val message = update.getJSONObject("message")
                        val chatId = message.getJSONObject("chat").getLong("id")
                        val text = message.optString("text")
                        if (chatId.toString() == ownerId) {
                            handleCommand(chatId, text)
                        }
                    }
                } catch (e: Exception) {
                    Log.e("VNM_LOG", "Listener error: ${e.message}")
                }
                Thread.sleep(2000)
            }
        }.start()
    }

    private fun getUpdates(): org.json.JSONArray? {
        return try {
            val url = "https://api.telegram.org/bot$botToken/getUpdates?offset=${lastUpdateId + 1}&timeout=10"
            val response = client.newCall(Request.Builder().url(url).build()).execute()
            val body = response.body?.string() ?: "{}"
            val json = JSONObject(body)
            if (json.getBoolean("ok")) {
                val updates = json.getJSONArray("result")
                if (updates.length() > 0) {
                    lastUpdateId = updates.getJSONObject(updates.length() - 1).getLong("update_id")
                }
                updates
            } else null
        } catch (e: Exception) {
            Log.e("VNM_LOG", "getUpdates failed: ${e.message}")
            null
        }
    }

    private fun handleCommand(chatId: Long, command: String) {
        when {
            command.equals("/start", true) -> sendMessage(chatId, "✅ VNM Nexus ready. Use /screenshot")
            command.equals("/screenshot", true) -> captureAndSendScreenshot(chatId)
            command.equals("/status", true) -> sendMessage(chatId, "🟢 Running")
            command.equals("/stop", true) -> {
                sendMessage(chatId, "Stopping...")
                isRunning = false
                stopSelf()
            }
            else -> sendMessage(chatId, "Commands: /start /screenshot /status /stop")
        }
    }

    private fun captureAndSendScreenshot(chatId: Long) {
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(metrics)   // استخدام getRealMetrics للحصول على الدقة الكاملة
            val width = metrics.widthPixels
            val height = metrics.heightPixels
            val density = metrics.densityDpi

            imageReader = ImageReader.newInstance(width, height, android.graphics.ImageFormat.RGB_565, 2)
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "ScreenCapture",
                width, height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader!!.surface, null, null
            )

            // الانتظار قليلاً لضمان تحديث الشاشة ثم التقاط الصورة
            Handler(Looper.getMainLooper()).postDelayed({
                val image = imageReader?.acquireLatestImage()
                if (image != null) {
                    try {
                        val planes = image.planes
                        val buffer = planes[0].buffer
                        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
                        bitmap.copyPixelsFromBuffer(buffer)
                        sendPhoto(chatId, bitmap)
                    } finally {
                        image.close()
                    }
                } else {
                    sendMessage(chatId, "❌ Screenshot failed: image is null")
                }
                // تنظيف الموارد
                virtualDisplay?.release()
                imageReader?.close()
                virtualDisplay = null
                imageReader = null
            }, 800)  // 800 ميلي ثانية مهلة كافية
        } catch (e: Exception) {
            Log.e("VNM_LOG", "capture error: ${e.message}")
            sendMessage(chatId, "Error: ${e.message}")
            virtualDisplay?.release()
            imageReader?.close()
            virtualDisplay = null
            imageReader = null
        }
    }

    private fun sendPhoto(chatId: Long, bitmap: Bitmap) {
        Thread {
            try {
                val stream = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, 80, stream)
                val file = File(cacheDir, "screenshot.jpg")
                FileOutputStream(file).write(stream.toByteArray())

                val requestBody = MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("chat_id", chatId.toString())
                    .addFormDataPart("photo", "screenshot.jpg", file.asRequestBody("image/jpeg".toMediaType()))
                    .build()

                val request = Request.Builder()
                    .url("https://api.telegram.org/bot$botToken/sendPhoto")
                    .post(requestBody)
                    .build()

                client.newCall(request).execute()
                file.delete()
            } catch (e: Exception) {
                Log.e("VNM_LOG", "sendPhoto error: ${e.message}")
            }
        }.start()
    }

    private fun sendMessage(chatId: Long, text: String) {
        Thread {
            try {
                val json = JSONObject().put("chat_id", chatId).put("text", text)
                val body = json.toString().toRequestBody("application/json".toMediaType())
                val request = Request.Builder()
                    .url("https://api.telegram.org/bot$botToken/sendMessage")
                    .post(body)
                    .build()
                client.newCall(request).execute()
            } catch (e: Exception) {
                Log.e("VNM_LOG", "sendMessage error: ${e.message}")
            }
        }.start()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "VNM_CHANNEL",
                "VNM Service",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        virtualDisplay?.release()
        imageReader?.close()
        if (::mediaProjection.isInitialized) {
            mediaProjection.stop()
        }
        super.onDestroy()
    }
}
