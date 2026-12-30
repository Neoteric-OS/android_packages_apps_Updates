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
package org.neoteric.ota.controller

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import org.neoteric.ota.R
import org.neoteric.ota.UpdaterReceiver
import org.neoteric.ota.UpdatesActivity
import org.neoteric.ota.UpdatesCheckReceiver
import org.neoteric.ota.misc.StringGenerator
import org.neoteric.ota.misc.Utils
import org.neoteric.ota.model.UpdateStatus
import java.text.NumberFormat

class UpdaterService : Service() {

    private val binder = LocalBinder()
    private var hasClients = false

    private lateinit var notificationManager: NotificationManager
    private lateinit var notificationBuilder: NotificationCompat.Builder
    private lateinit var notificationStyle: NotificationCompat.BigTextStyle
    lateinit var updaterController: UpdaterController
        private set

    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UpdaterController.ACTION_UPDATE_STATUS -> {
                    val status = intent.getSerializableExtra(
                        UpdaterController.EXTRA_STATUS,
                        UpdateStatus::class.java,
                    ) ?: return
                    handleUpdateStatusChange(status)
                }
                UpdaterController.ACTION_DOWNLOAD_PROGRESS -> handleDownloadProgressChange()
                UpdaterController.ACTION_INSTALL_PROGRESS -> handleInstallProgress()
                UpdaterController.ACTION_UPDATE_REMOVED -> {
                    notificationBuilder.setExtras(null)
                    notificationManager.cancel(NOTIFICATION_ID)
                }
                ABUpdateInstaller.ACTION_RESTART_PENDING -> {
                    stopForeground(STOP_FOREGROUND_DETACH)
                    notificationBuilder
                        .clearActions()
                        .setStyle(null)
                        .setSmallIcon(R.drawable.ic_system_update)
                        .setProgress(0, 0, false)
                        .addAction(
                            R.drawable.ic_system_update,
                            getString(R.string.reboot),
                            getRebootPendingIntent(),
                        )
                        .setOngoing(true)
                        .setAutoCancel(false)
                    setNotificationTitle(getString(R.string.installing_update_finished))
                    notificationManager.notify(NOTIFICATION_ID, notificationBuilder.build())
                    tryStopSelf()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        updaterController = UpdaterController.getInstance(this)
        notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(
            NotificationChannel(
                ONGOING_NOTIFICATION_CHANNEL,
                getString(R.string.ongoing_channel_title),
                NotificationManager.IMPORTANCE_LOW,
            )
        )

        notificationStyle = NotificationCompat.BigTextStyle()
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, UpdatesActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        notificationBuilder = NotificationCompat.Builder(this, ONGOING_NOTIFICATION_CHANNEL)
            .setSmallIcon(R.drawable.ic_system_update)
            .setShowWhen(false)
            .setStyle(notificationStyle)
            .setContentIntent(contentIntent)

        val filter = IntentFilter().apply {
            addAction(UpdaterController.ACTION_DOWNLOAD_PROGRESS)
            addAction(UpdaterController.ACTION_INSTALL_PROGRESS)
            addAction(UpdaterController.ACTION_UPDATE_STATUS)
            addAction(UpdaterController.ACTION_UPDATE_REMOVED)
            addAction(ABUpdateInstaller.ACTION_RESTART_PENDING)
        }
        LocalBroadcastManager.getInstance(this).registerReceiver(broadcastReceiver, filter)
    }

    override fun onDestroy() {
        LocalBroadcastManager.getInstance(this).unregisterReceiver(broadcastReceiver)
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder {
        hasClients = true
        return binder
    }

    override fun onUnbind(intent: Intent): Boolean {
        hasClients = false
        tryStopSelf()
        return false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "Starting service")
        when (intent?.action) {
            null -> {
                if (Utils.isABDevice) {
                    Thread {
                        Log.d(TAG, "Binding ABUpdateInstaller")
                        ABUpdateInstaller.getInstance(this, updaterController).reconnect()
                    }.start()
                }
            }
            ACTION_DOWNLOAD_CONTROL -> {
                when (intent.getIntExtra(EXTRA_DOWNLOAD_CONTROL, -1)) {
                    DOWNLOAD_RESUME -> updaterController.resumeDownload()
                    DOWNLOAD_PAUSE -> updaterController.pauseDownload()
                    else -> Log.e(TAG, "Unknown download action")
                }
            }
            ACTION_INSTALL_UPDATE -> {
                val update = updaterController.currentUpdate
                if (update == null || Utils.getPersistentStatus(this) != UpdateStatus.Persistent.VERIFIED) {
                    Log.e(TAG, "Cannot install: ${update?.downloadId} is not verified")
                } else if (Utils.isABDevice) {
                    ABUpdateInstaller.getInstance(this, updaterController).install()
                } else {
                    UpdateInstaller.getInstance(this, updaterController).install()
                }
            }
        }
        return if (ABUpdateInstaller.isInstallingUpdate(this)) START_STICKY else START_NOT_STICKY
    }

    private fun tryStopSelf() {
        if (!hasClients && !updaterController.hasActiveDownloads && !updaterController.isInstallingUpdate) {
            Log.d(TAG, "Service no longer needed, stopping")
            stopSelf()
        }
    }

    private fun handleUpdateStatusChange(status: UpdateStatus) {
        notificationManager.cancel(UpdatesCheckReceiver.NOTIFICATION_ID)
        if (ABUpdateInstaller.needsReboot()) return

        when (status) {
            UpdateStatus.DELETED -> {
                stopForeground(STOP_FOREGROUND_DETACH)
                notificationBuilder.setOngoing(false)
                notificationManager.cancel(NOTIFICATION_ID)
                tryStopSelf()
            }
            UpdateStatus.STARTING -> {
                notificationManager.cancel(NOTIFICATION_ID)
                notificationBuilder
                    .clearActions()
                    .setProgress(0, 0, true)
                    .setStyle(notificationStyle)
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setOngoing(true)
                    .setAutoCancel(false)
                setNotificationTitle(getString(R.string.download_starting_notification))
                val notification = notificationBuilder.build()
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
                notificationManager.notify(NOTIFICATION_ID, notification)
            }
            UpdateStatus.DOWNLOADING -> {
                notificationBuilder
                    .clearActions()
                    .setStyle(notificationStyle)
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .addAction(
                        R.drawable.ic_pause,
                        getString(R.string.pause_button),
                        getDownloadControlPendingIntent(DOWNLOAD_PAUSE),
                    )
                    .setOngoing(true)
                    .setAutoCancel(false)
                updateDownloadProgressNotification()
            }
            UpdateStatus.PAUSED -> {
                stopForeground(STOP_FOREGROUND_DETACH)
                val progress = if (updaterController.currentUpdate != null) {
                    updaterController.downloadInfo.progress.coerceIn(0, 100)
                } else {
                    0
                }
                notificationBuilder
                    .clearActions()
                    .setProgress(100, progress, false)
                    .setStyle(notificationStyle)
                    .setSmallIcon(R.drawable.ic_pause)
                    .addAction(
                        R.drawable.ic_updateui_resume,
                        getString(R.string.resume_button),
                        getDownloadControlPendingIntent(DOWNLOAD_RESUME),
                    )
                    .setOngoing(false)
                    .setAutoCancel(false)
                setNotificationTitle(getString(R.string.download_paused_notification))
                notificationManager.notify(NOTIFICATION_ID, notificationBuilder.build())
                tryStopSelf()
            }
            UpdateStatus.DOWNLOAD_ERROR -> {
                stopForeground(STOP_FOREGROUND_DETACH)
                notificationBuilder
                    .clearActions()
                    .setProgress(0, 0, false)
                    .setStyle(notificationStyle)
                    .setSmallIcon(R.drawable.ic_warning)
                    .setOngoing(false)
                    .setAutoCancel(false)
                setNotificationTitle(getString(R.string.download_paused_error_notification))
                notificationManager.notify(NOTIFICATION_ID, notificationBuilder.build())
                tryStopSelf()
            }
            UpdateStatus.VERIFYING -> {
                notificationManager.cancel(NOTIFICATION_ID)
                notificationBuilder
                    .clearActions()
                    .setOngoing(false)
                    .setProgress(0, 0, true)
                    .setStyle(notificationStyle)
                    .setSmallIcon(R.drawable.ic_system_update)
                setNotificationTitle(getString(R.string.verifying_download_notification))
                notificationManager.notify(NOTIFICATION_ID, notificationBuilder.build())
            }
            UpdateStatus.VERIFIED -> {
                showTerminalNotification(
                    iconRes = R.drawable.ic_system_update,
                    titleRes = R.string.download_completed_notification,
                    detachForeground = true,
                )
                tryStopSelf()
            }
            UpdateStatus.VERIFICATION_FAILED -> {
                showTerminalNotification(
                    iconRes = R.drawable.ic_warning,
                    titleRes = R.string.verification_failed_notification,
                    detachForeground = true,
                )
                tryStopSelf()
            }
            UpdateStatus.INSTALLING -> {
                notificationBuilder
                    .clearActions()
                    .setStyle(notificationStyle)
                    .setSmallIcon(R.drawable.ic_system_update)
                    .setProgress(0, 0, true)
                    .setOngoing(true)
                    .setAutoCancel(false)
                val titleRes = if (UpdateInstaller.isInstalling()) {
                    R.string.dialog_prepare_zip_message
                } else {
                    R.string.installing_update
                }
                setNotificationTitle(getString(titleRes))
                val notification = notificationBuilder.build()
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
                notificationManager.notify(NOTIFICATION_ID, notification)
            }
            UpdateStatus.INSTALLATION_FAILED -> {
                showTerminalNotification(
                    iconRes = R.drawable.ic_warning,
                    titleRes = R.string.installing_update_error,
                    detachForeground = true,
                )
                tryStopSelf()
            }
            UpdateStatus.UNKNOWN -> notificationManager.cancel(NOTIFICATION_ID)
            UpdateStatus.DOWNLOADED -> Unit
        }
    }

    private fun showTerminalNotification(
        iconRes: Int,
        titleRes: Int,
        detachForeground: Boolean,
    ) {
        if (detachForeground) {
            stopForeground(STOP_FOREGROUND_DETACH)
            notificationManager.cancel(NOTIFICATION_ID)
        }
        notificationBuilder
            .clearActions()
            .setStyle(null)
            .setSmallIcon(iconRes)
            .setProgress(0, 0, false)
            .setOngoing(false)
            .setAutoCancel(true)
        setNotificationTitle(getString(titleRes))
        notificationManager.notify(NOTIFICATION_ID, notificationBuilder.build())
    }

    private fun handleDownloadProgressChange() {
        if (!updaterController.isDownloading) return
        updateDownloadProgressNotification()
    }

    private fun updateDownloadProgressNotification() {
        val downloadInfo = updaterController.downloadInfo
        val progress = downloadInfo.progress.coerceIn(0, 100)
        notificationBuilder.setProgress(100, progress, progress == 0)
        val percentage = NumberFormat.getPercentInstance().format(progress / 100.0)
        setNotificationTitle(getString(R.string.downloading_notification))
        val eta = downloadInfo.eta
        if (eta > 0L) {
            val etaString = StringGenerator.formatETA(this, eta * 1_000L)
            notificationBuilder.setContentText(etaString)
            notificationStyle.bigText(etaString)
        }
        notificationStyle.setSummaryText(percentage)
        notificationManager.notify(NOTIFICATION_ID, notificationBuilder.build())
    }

    private fun handleInstallProgress() {
        val installInfo = updaterController.installInfo
        val progress = installInfo.progress.coerceIn(0, 100)
        notificationBuilder.setProgress(100, progress, installInfo.progress <= 0)
        val percent = NumberFormat.getPercentInstance().format(progress / 100.0)
        val titleRes = when {
            UpdateInstaller.isInstalling() -> R.string.dialog_prepare_zip_message
            installInfo.finalizing -> R.string.finalizing_package
            else -> R.string.installing_update
        }
        setNotificationTitle(getString(titleRes))
        notificationStyle.setSummaryText(percent)
        notificationManager.notify(NOTIFICATION_ID, notificationBuilder.build())
    }

    private fun setNotificationTitle(title: String) {
        notificationStyle.setSummaryText(null)
        notificationStyle.bigText(null)
        notificationBuilder.setContentTitle(title)
        notificationBuilder.setContentText(null)
    }

    private fun getDownloadControlPendingIntent(control: Int): PendingIntent {
        val intent = Intent(this, UpdaterService::class.java).apply {
            action = ACTION_DOWNLOAD_CONTROL
            putExtra(EXTRA_DOWNLOAD_CONTROL, control)
        }
        return PendingIntent.getService(
            this,
            control,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun getRebootPendingIntent(): PendingIntent {
        val intent = Intent(this, UpdaterReceiver::class.java).apply {
            action = UpdaterReceiver.ACTION_INSTALL_REBOOT
        }
        return PendingIntent.getBroadcast(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    inner class LocalBinder : Binder() {
        val service: UpdaterService
            get() = this@UpdaterService
    }

    companion object {
        private const val TAG = "UpdaterService"
        private const val ONGOING_NOTIFICATION_CHANNEL = "ongoing_notification_channel"
        private const val NOTIFICATION_ID = 10

        const val ACTION_DOWNLOAD_CONTROL = "action_download_control"
        const val EXTRA_DOWNLOAD_CONTROL = "extra_download_control"
        const val ACTION_INSTALL_UPDATE = "action_install_update"

        const val DOWNLOAD_RESUME = 0
        const val DOWNLOAD_PAUSE = 1
    }
}
