package com.carwithin.sender.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/**
 * 投屏前台服务。
 *
 * Android 14 起，`getMediaProjection` 必须在已经启动的 mediaProjection 前台服务里调用，
 * 所以授权结果（resultCode + data）是通过 Intent 带进来的，投影对象在这里创建。
 */
class ScreenStreamService : Service() {

    companion object {
        const val ACTION_START = "com.carwithin.sender.action.START"
        const val ACTION_STOP = "com.carwithin.sender.action.STOP"

        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_DATA = "data"
        private const val EXTRA_WIDTH = "width"
        private const val EXTRA_HEIGHT = "height"
        private const val EXTRA_FPS = "fps"
        private const val EXTRA_BITRATE = "bitrate"
        private const val EXTRA_PORT = "port"
        private const val EXTRA_DPI = "dpi"

        private const val CHANNEL_ID = "cw-stream"
        private const val NOTIFICATION_ID = 4201

        fun start(context: Context, resultCode: Int, data: Intent, config: StreamEngine.Config) {
            val intent = Intent(context, ScreenStreamService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_DATA, data)
                putExtra(EXTRA_WIDTH, config.width)
                putExtra(EXTRA_HEIGHT, config.height)
                putExtra(EXTRA_FPS, config.fps)
                putExtra(EXTRA_BITRATE, config.bitrate)
                putExtra(EXTRA_PORT, config.port)
                putExtra(EXTRA_DPI, config.dpi)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, ScreenStreamService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (_: Throwable) {
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            StreamEngine.stop()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        createChannel()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra(EXTRA_DATA) as? Intent
        if (data == null) {
            StreamEngine.stop()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val config = StreamEngine.Config(
            width = intent.getIntExtra(EXTRA_WIDTH, 1280),
            height = intent.getIntExtra(EXTRA_HEIGHT, 720),
            fps = intent.getIntExtra(EXTRA_FPS, 30),
            bitrate = intent.getIntExtra(EXTRA_BITRATE, 4_000_000),
            port = intent.getIntExtra(EXTRA_PORT, 9888),
            dpi = intent.getIntExtra(EXTRA_DPI, 160)
        )

        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            manager.getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            null
        }

        if (projection == null) {
            StreamEngine.stop()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        StreamEngine.start(projection, config)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        StreamEngine.stop()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "投屏", NotificationManager.IMPORTANCE_LOW).apply {
                description = "屏幕投送运行状态"
                setShowBadge(false)
            }
        )
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("正在投送屏幕")
            .setContentText("接收端可用浏览器或 CarWithin 接收端 App 连接")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
