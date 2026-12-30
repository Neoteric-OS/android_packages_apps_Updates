/*
 * Copyright (C) 2017-2022 The LineageOS Project
 * Copyright (C) 2019 The PixelExperience Project
 * Copyright (C) 2025-2026 Neoteric OS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.neoteric.ota

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import org.neoteric.ota.misc.FileUtils
import java.io.File
import java.io.IOException
import java.nio.channels.ClosedByInterruptException
import java.text.NumberFormat

class ExportUpdateService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var broadcastManager: LocalBroadcastManager

    @Volatile
    private var isExporting = false

    private var exportThread: Thread? = null
    private var currentDestination: File? = null

    override fun onCreate() {
        super.onCreate()
        broadcastManager = LocalBroadcastManager.getInstance(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_EXPORTING -> {
                if (isExporting) {
                    Log.e(TAG, "Already exporting an update")
                    notifyExportStatusChanged(EXPORT_STATUS_ALREADY_RUNNING)
                    return START_NOT_STICKY
                }
                val source = intent.getSerializableExtra(EXTRA_SOURCE_FILE, File::class.java)
                val destination = intent.getSerializableExtra(EXTRA_DEST_FILE, File::class.java)
                if (source == null || destination == null) {
                    Log.e(TAG, "Missing source or destination file")
                    notifyExportStatusChanged(EXPORT_STATUS_FAILED)
                    stopSelf()
                    return START_NOT_STICKY
                }
                isExporting = true
                startExporting(source, destination)
            }
            ACTION_STOP_EXPORTING -> {
                if (isExporting) {
                    exportThread?.interrupt()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    try {
                        exportThread?.join()
                    } catch (_: InterruptedException) {
                        Log.e(TAG, "Error while waiting for export thread")
                    }
                    cleanUpDestination()
                    isExporting = false
                }
            }
            else -> Log.e(TAG, "No action specified")
        }

        if (!isExporting) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun notifyExportStatusChanged(status: Int) {
        mainHandler.postDelayed({
            val intent = Intent(ACTION_EXPORT_STATUS).putExtra(EXTRA_EXPORT_STATUS, status)
            broadcastManager.sendBroadcast(intent)
        }, BROADCAST_DELAY_MS)
    }

    private fun startExporting(source: File, destination: File) {
        currentDestination = destination
        notifyExportStatusChanged(EXPORT_STATUS_RUNNING)

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(
            NotificationChannel(
                EXPORT_NOTIFICATION_CHANNEL,
                getString(R.string.export_channel_title),
                NotificationManager.IMPORTANCE_LOW,
            )
        )

        val notificationStyle = NotificationCompat.BigTextStyle()
            .setBigContentTitle(getString(R.string.dialog_export_title))
            .bigText(destination.name)

        val notificationBuilder = NotificationCompat.Builder(this, EXPORT_NOTIFICATION_CHANNEL)
            .setContentTitle(getString(R.string.dialog_export_title))
            .setStyle(notificationStyle)
            .setSmallIcon(R.drawable.ic_system_update)
            .addAction(
                R.drawable.ic_pause,
                getString(android.R.string.cancel),
                getStopPendingIntent(),
            )

        val initialNotification = notificationBuilder.build()
        startForeground(
            NOTIFICATION_ID,
            initialNotification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
        notificationManager.notify(NOTIFICATION_ID, initialNotification)

        fun finishNotification(status: Int, titleRes: Int, contentText: String?) {
            notifyExportStatusChanged(status)
            val title = getString(titleRes)
            notificationStyle
                .setSummaryText(null)
                .setBigContentTitle(title)
            notificationBuilder
                .setContentTitle(title)
                .setProgress(0, 0, false)
                .setContentText(contentText)
                .clearActions()
            notificationManager.notify(NOTIFICATION_ID, notificationBuilder.build())
            stopForeground(STOP_FOREGROUND_DETACH)
        }

        exportThread = Thread {
            var lastUpdate = -1L
            try {
                cleanUpDestination()
                FileUtils.copyFile(source, destination) { progress ->
                    val now = SystemClock.elapsedRealtime()
                    if (lastUpdate < 0 || now - lastUpdate > PROGRESS_UPDATE_INTERVAL_MS) {
                        val clamped = progress.coerceIn(0, 100)
                        val percent = NumberFormat.getPercentInstance().format(clamped / 100.0)
                        notificationStyle.setSummaryText(percent)
                        notificationBuilder.setProgress(100, clamped, progress <= 0)
                        notificationManager.notify(NOTIFICATION_ID, notificationBuilder.build())
                        lastUpdate = now
                    }
                }
                isExporting = false
                if (!Thread.currentThread().isInterrupted) {
                    Log.d(TAG, "Export completed")
                    finishNotification(
                        status = EXPORT_STATUS_SUCCESS,
                        titleRes = R.string.notification_export_success,
                        contentText = destination.name,
                    )
                } else {
                    Log.d(TAG, "Export aborted")
                    cleanUpDestination()
                }
            } catch (_: ClosedByInterruptException) {
                isExporting = false
                Log.d(TAG, "Export aborted")
                cleanUpDestination()
            } catch (e: IOException) {
                isExporting = false
                if (Thread.currentThread().isInterrupted) {
                    Log.d(TAG, "Export aborted")
                    cleanUpDestination()
                } else {
                    Log.e(TAG, "Could not copy file", e)
                    finishNotification(
                        status = EXPORT_STATUS_FAILED,
                        titleRes = R.string.notification_export_fail,
                        contentText = null,
                    )
                }
            } finally {
                stopSelf()
            }
        }.also { it.start() }
    }

    private fun cleanUpDestination() {
        currentDestination?.let { dest ->
            if (dest.exists()) {
                dest.delete()
            }
        }
    }

    private fun getStopPendingIntent(): PendingIntent {
        val intent = Intent(this, ExportUpdateService::class.java).apply {
            action = ACTION_STOP_EXPORTING
        }
        return PendingIntent.getService(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        private const val TAG = "ExportUpdateService"
        private const val NOTIFICATION_ID = 16
        private const val EXPORT_NOTIFICATION_CHANNEL = "export_notification_channel"
        private const val PROGRESS_UPDATE_INTERVAL_MS = 500L
        private const val BROADCAST_DELAY_MS = 500L

        const val ACTION_EXPORT_STATUS = "action_export_status"
        const val EXTRA_EXPORT_STATUS = "extra_export_status"
        const val EXPORT_STATUS_RUNNING = 0
        const val EXPORT_STATUS_ALREADY_RUNNING = 1
        const val EXPORT_STATUS_SUCCESS = 2
        const val EXPORT_STATUS_FAILED = 3

        const val ACTION_START_EXPORTING = "start_exporting"
        const val ACTION_STOP_EXPORTING = "stop_exporting"
        const val EXTRA_SOURCE_FILE = "source_file"
        const val EXTRA_DEST_FILE = "dest_file"
    }
}
