package com.example.screencast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import java.io.ByteArrayOutputStream

class ScreenCaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val NOTIFICATION_ID = 55106
        const val CHANNEL_ID = "swiftcast_mirror_channel"
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            super.onStop()
            try {
                stopSelf()
            } catch (e: Exception) {}
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val resultData = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)

        if (resultCode == 0 || resultData == null) {
            DebugLogger.log("ScreenCaptureService", "Missing screen capture results or target parameters", DebugLogger.LogType.ERROR)
            stopSelf()
            return START_NOT_STICKY
        }

        // Start Foreground with mediaProjection type FIRST (Strict requirement for Android 14/15+)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }

        try {
            startForeground(NOTIFICATION_ID, createNotification(), type)
            DebugLogger.log("ScreenCaptureService", "Service successfully in foreground of type mediaProjection", DebugLogger.LogType.INFO)
        } catch (e: Exception) {
            DebugLogger.log("ScreenCaptureService", "Failed starting media projection foreground service: ${e.message}", DebugLogger.LogType.ERROR)
            stopSelf()
            return START_NOT_STICKY
        }

        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            mediaProjection = mpManager.getMediaProjection(resultCode, resultData)
            DebugLogger.log("ScreenCaptureService", "Successfully acquired MediaProjection token from manager", DebugLogger.LogType.SUCCESS)
        } catch (e: Exception) {
            DebugLogger.log("ScreenCaptureService", "Failed to obtain MediaProjection token from system: ${e.message}", DebugLogger.LogType.ERROR)
            stopSelf()
            return START_NOT_STICKY
        }

        if (mediaProjection == null) {
            DebugLogger.log("ScreenCaptureService", "MediaProjection instance is unexpectedly null", DebugLogger.LogType.ERROR)
            stopSelf()
            return START_NOT_STICKY
        }

        StreamManager.isMirroring.value = true
        startMirroring()
        return START_STICKY
    }

    private fun startMirroring() {
        handlerThread = HandlerThread("ScreenCaptureThread")
        handlerThread?.start()
        handler = Handler(handlerThread!!.looper)

        // Register MediaProjection Callback for proper lifecycle disposal and OS audit compliance
        try {
            mediaProjection?.registerCallback(projectionCallback, handler)
        } catch (e: Exception) {
            Log.e("ScreenCaptureService", "Failed to register MediaProjection callback: ${e.message}")
        }

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                display?.getRealMetrics(metrics)
            } catch (e: Exception) {
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(metrics)
            }
        } else {
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
        }

        val screenWidth = metrics.widthPixels
        val screenHeight = metrics.heightPixels
        val density = metrics.densityDpi

        // Compress resolution scale to 0.5f to achieve ultra high performance and sub-100ms lag on TV Browser
        val scale = 0.5f
        val width = (screenWidth * scale).toInt()
        val height = (screenHeight * scale).toInt()

        Log.d("ScreenCaptureService", "Starting virtual display size ${width}x${height}")

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "SwiftCastMirrorDisplay",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            handler
        )

        imageReader?.setOnImageAvailableListener({ reader ->
            val image = try {
                reader.acquireLatestImage()
            } catch (e: Exception) {
                null
            } ?: return@setOnImageAvailableListener

            try {
                val planes = image.planes
                val buffer = planes[0].buffer
                val pixelStride = planes[0].pixelStride
                val rowStride = planes[0].rowStride
                val rowPadding = rowStride - pixelStride * width

                // Create bitmap from output buffer
                val bitmapWidth = width + rowPadding / pixelStride
                val bitmap = Bitmap.createBitmap(bitmapWidth, height, Bitmap.Config.ARGB_8888)
                bitmap.copyPixelsFromBuffer(buffer)

                // If virtual display includes row padding, crop it appropriately
                val finalBitmap = if (rowPadding > 0) {
                    Bitmap.createBitmap(bitmap, 0, 0, width, height)
                } else {
                    bitmap
                }

                // Compress to size-efficient, quality-retaining JPEG byte array
                val out = ByteArrayOutputStream()
                finalBitmap.compress(Bitmap.CompressFormat.JPEG, 65, out)
                val bytes = out.toByteArray()

                if (finalBitmap != bitmap) {
                    finalBitmap.recycle()
                }
                bitmap.recycle()

                // Emit new live JPEG frame to all connected clients (browser, active casting session)
                StreamManager.frameFlow.tryEmit(bytes)

            } catch (e: Exception) {
                Log.e("ScreenCaptureService", "Core image processor crash: ${e.message}")
            } finally {
                image.close()
            }
        }, handler)
    }

    override fun onDestroy() {
        super.onDestroy()
        StreamManager.isMirroring.value = false
        stopMirroring()
    }

    private fun stopMirroring() {
        try {
            virtualDisplay?.release()
        } catch (e: Exception) {}
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (e: Exception) {}
        imageReader = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
        } catch (e: Exception) {}

        try {
            mediaProjection?.stop()
        } catch (e: Exception) {}
        mediaProjection = null

        try {
            handlerThread?.quit()
        } catch (e: Exception) {}
        handlerThread = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = "Screen Mirror Stream"
            val descriptionText = "Service for active casting screen sessions on Smart TV."
            val importance = NotificationManager.IMPORTANCE_LOW
            val channel = NotificationChannel(CHANNEL_ID, name, importance).apply {
                description = descriptionText
            }
            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SwiftCast: Casting Active")
            .setContentText("Casting screen content stream over Wi-Fi network.")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()
    }
}
