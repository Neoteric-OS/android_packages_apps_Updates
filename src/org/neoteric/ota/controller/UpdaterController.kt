/*
 * Copyright (C) 2017 The LineageOS Project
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

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import org.neoteric.ota.download.DownloadClient
import org.neoteric.ota.misc.Utils
import org.neoteric.ota.model.Update
import org.neoteric.ota.model.UpdateStatus
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

class UpdaterController private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val broadcastManager = LocalBroadcastManager.getInstance(appContext)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val downloadRoot = Utils.downloadPath
    private val wakeLock: PowerManager.WakeLock =
        appContext.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Updates:UpdaterController")
            .apply { setReferenceCounted(false) }

    val downloadInfo = DownloadInfo()
    val installInfo = InstallInfo()

    private val downloadEntry = DownloadEntry()

    @Volatile
    var isVerifyingUpdate: Boolean = false
        private set

    val currentUpdate: Update?
        get() = downloadEntry.update

    val hasActiveDownloads: Boolean
        get() = downloadEntry.downloadClient != null

    val isDownloading: Boolean
        get() = downloadEntry.isValid && hasActiveDownloads

    val isInstallingUpdate: Boolean
        get() = UpdateInstaller.isInstalling() || ABUpdateInstaller.isInstallingUpdate(appContext)

    val isInstallingABUpdate: Boolean
        get() = ABUpdateInstaller.isInstallingUpdate(appContext)

    internal fun notifyUpdateChange(status: UpdateStatus) {
        mainHandler.postDelayed({
            val intent = Intent(ACTION_UPDATE_STATUS).putExtra(EXTRA_STATUS, status)
            broadcastManager.sendBroadcast(intent)
        }, BROADCAST_DELAY_MS)
    }

    fun notifyNetworkUnavailable() {
        mainHandler.postDelayed({
            broadcastManager.sendBroadcast(Intent(ACTION_NETWORK_UNAVAILABLE))
        }, BROADCAST_DELAY_MS)
    }

    private fun notifyUpdateDelete() {
        broadcastManager.sendBroadcast(Intent(ACTION_UPDATE_REMOVED))
    }

    private fun notifyDownloadProgress() {
        broadcastManager.sendBroadcast(Intent(ACTION_DOWNLOAD_PROGRESS))
    }

    internal fun notifyInstallProgress() {
        broadcastManager.sendBroadcast(Intent(ACTION_INSTALL_PROGRESS))
    }

    private fun tryReleaseWakelock() {
        if (!hasActiveDownloads && wakeLock.isHeld) {
            wakeLock.release()
        }
    }

    private fun createDownloadCallback(generation: Long): DownloadClient.DownloadCallback =
        object : DownloadClient.DownloadCallback {
            override fun onResponse(headers: DownloadClient.Headers) {
                if (downloadEntry.generation != generation) return
                val update = downloadEntry.update ?: return
                if (headers.get("Content-Range") == null) {
                    headers.get("Content-Length")?.let { contentLength ->
                        val size = contentLength.toLongOrNull()
                        if (size != null && size > 0L) {
                            update.fileSize = size
                        } else {
                            Log.e(TAG, "Could not parse content-length: $contentLength")
                        }
                    }
                }
                update.status = UpdateStatus.DOWNLOADING
                Utils.setPersistentStatus(appContext, UpdateStatus.Persistent.DOWNLOADING)
                notifyUpdateChange(UpdateStatus.DOWNLOADING)
            }

            override fun onSuccess() {
                if (downloadEntry.generation != generation) return
                Log.d(TAG, "Download complete")
                downloadEntry.update?.status = UpdateStatus.VERIFYING
                downloadEntry.downloadClient = null
                verifyUpdateAsync()
                notifyUpdateChange(UpdateStatus.VERIFYING)
                tryReleaseWakelock()
            }

            override fun onFailure(cancelled: Boolean) {
                if (downloadEntry.generation != generation) {
                    tryReleaseWakelock()
                    return
                }
                if (cancelled) {
                    Log.d(TAG, "Download cancelled")
                } else {
                    Log.e(TAG, "Download failed")
                    downloadEntry.downloadClient = null
                    downloadEntry.update?.status = UpdateStatus.DOWNLOAD_ERROR
                    resetDownloadInfo()
                    notifyUpdateChange(UpdateStatus.DOWNLOAD_ERROR)
                    removeUpdate(cleanupLocalOnly = true)
                }
                tryReleaseWakelock()
            }
        }

    private fun createProgressListener(generation: Long): DownloadClient.ProgressListener =
        object : DownloadClient.ProgressListener {
            private var lastUpdate = 0L
            private var lastProgress = -1

            override fun update(bytesRead: Long, contentLength: Long, speed: Long, eta: Long) {
                if (downloadEntry.generation != generation || !isDownloading) return
                val update = downloadEntry.update ?: return
                if (contentLength > 0L && update.fileSize != contentLength) {
                    update.fileSize = contentLength
                }
                val totalLength = if (contentLength > 0L) contentLength else update.fileSize
                if (totalLength <= 0L) return

                val now = SystemClock.elapsedRealtime()
                val progress = ((bytesRead * 100.0) / totalLength).roundToInt().coerceIn(0, 100)
                if (progress != lastProgress || now - lastUpdate > MAX_REPORT_INTERVAL_MS) {
                    lastProgress = progress
                    lastUpdate = now
                    downloadInfo.progress = progress
                    downloadInfo.eta = eta
                    notifyDownloadProgress()
                }
            }
        }

    @Synchronized
    @SuppressLint("SetWorldReadable")
    private fun verifyUpdateAsync() {
        if (isVerifyingUpdate) return
        isVerifyingUpdate = true
        Thread {
            val update = downloadEntry.update
            if (update != null) {
                val file = update.file
                val status = if (file != null && file.exists() && verifyPackage(file, update.hash)) {
                    file.setReadable(true, false)
                    Utils.setPersistentStatus(appContext, UpdateStatus.Persistent.VERIFIED)
                    UpdateStatus.VERIFIED
                } else {
                    Utils.setPersistentStatus(appContext, UpdateStatus.Persistent.UNKNOWN)
                    resetDownloadInfo()
                    UpdateStatus.VERIFICATION_FAILED
                }
                update.status = status
                downloadEntry.update?.let { current ->
                    if (current.downloadId == update.downloadId) {
                        current.status = status
                    }
                }
                isVerifyingUpdate = false
                notifyUpdateChange(status)
            } else {
                isVerifyingUpdate = false
            }
        }.start()
    }

    private fun verifyPackage(file: File, expectedHash: String): Boolean {
        val actualHash = Utils.calculateMD5(file)
        if (actualHash != null && actualHash.equals(expectedHash, ignoreCase = true)) {
            Log.d(TAG, "Verification successful")
            return true
        }
        Log.e(TAG, "Verification failed (MD5 mismatch)")
        if (file.exists()) {
            file.delete()
        }
        return false
    }

    fun addUpdate(updateInfo: Update) {
        val existing = downloadEntry.update
        if (existing != null && (isDownloading || isVerifyingUpdate || isInstallingUpdate)) {
            Log.d(
                TAG,
                "Active operation in progress for ${existing.downloadId}, keeping current entry"
            )
            notifyUpdateChange(existing.status)
            return
        }

        if (downloadEntry.isValid) {
            Log.d(TAG, "Download (${updateInfo.downloadId}) already added")
        } else {
            Log.d(TAG, "Adding download: ${updateInfo.downloadId}")
        }
        val update = updateInfo.copy()
        downloadEntry.update = update
        val destination = File(downloadRoot, update.name)

        when (Utils.getPersistentStatus(appContext)) {
            UpdateStatus.Persistent.VERIFIED -> {
                if (destination.exists()) {
                    update.file = destination
                    if (isInstallingUpdate || update.isLocal) {
                        update.status = UpdateStatus.INSTALLING
                    } else {
                        Utils.setPersistentStatus(appContext, UpdateStatus.Persistent.DOWNLOADING)
                        update.status = UpdateStatus.VERIFYING
                        verifyUpdateAsync()
                    }
                } else {
                    update.status = UpdateStatus.UNKNOWN
                    Utils.setPersistentStatus(appContext, UpdateStatus.Persistent.UNKNOWN)
                }
            }
            UpdateStatus.Persistent.DOWNLOADING,
            UpdateStatus.Persistent.STARTING_DOWNLOAD,
            -> {
                when {
                    isDownloading -> {
                        update.file = destination
                        update.status = if (
                            Utils.getPersistentStatus(appContext) == UpdateStatus.Persistent.STARTING_DOWNLOAD
                        ) {
                            UpdateStatus.STARTING
                        } else {
                            UpdateStatus.DOWNLOADING
                        }
                    }
                    isVerifyingUpdate -> {
                        update.file = destination
                        update.status = UpdateStatus.VERIFYING
                    }
                    destination.exists() && destination.length() > 0L -> {
                        update.file = destination
                        update.status = UpdateStatus.PAUSED
                        downloadInfo.eta = 0L
                        if (update.fileSize > 0L) {
                            downloadInfo.progress =
                                ((destination.length() * 100.0) / update.fileSize)
                                    .roundToInt()
                                    .coerceIn(0, 100)
                        }
                        Utils.setPersistentStatus(appContext, UpdateStatus.Persistent.DOWNLOADING)
                    }
                    else -> {
                        update.status = UpdateStatus.UNKNOWN
                        resetDownloadInfo()
                        Utils.setPersistentStatus(appContext, UpdateStatus.Persistent.UNKNOWN)
                    }
                }
            }
            else -> {
                update.status = UpdateStatus.UNKNOWN
                Utils.setPersistentStatus(appContext, UpdateStatus.Persistent.UNKNOWN)
            }
        }
        notifyUpdateChange(update.status)
    }

    private fun resetDownloadInfo() {
        downloadInfo.progress = 0
        downloadInfo.eta = 0L
    }

    private fun buildDownloadClient(
        update: Update,
        destination: File,
        generation: Long,
    ): DownloadClient? =
        try {
            DownloadClient.create(
                url = update.downloadUrl,
                destination = destination,
                callback = createDownloadCallback(generation),
                progressListener = createProgressListener(generation),
                useDuplicateLinks = true,
            )
        } catch (e: IOException) {
            Log.e(TAG, "Could not build download client", e)
            update.status = UpdateStatus.DOWNLOAD_ERROR
            notifyUpdateChange(UpdateStatus.DOWNLOAD_ERROR)
            removeUpdate(cleanupLocalOnly = true)
            null
        }

    fun startDownload() {
        if (isDownloading) {
            Log.d(TAG, "Already started")
            return
        }
        val update = downloadEntry.update ?: return
        Log.d(TAG, "Starting download")
        resetDownloadInfo()
        Utils.cleanupDownloadsDir()

        val destination = File(downloadRoot, update.name)
        update.file = destination
        val generation = ++downloadEntry.generation
        val downloadClient = buildDownloadClient(update, destination, generation) ?: return
        beginDownload(update, downloadClient, resume = false)
    }

    fun resumeDownload() {
        if (isDownloading) {
            Log.d(TAG, "Already downloading")
            return
        }
        val update = downloadEntry.update ?: return
        Log.d(TAG, "Resuming download")
        val file = update.file
        if (file == null || !file.exists()) {
            Log.e(TAG, "The destination file doesn't exist, can't resume")
            update.status = UpdateStatus.DOWNLOAD_ERROR
            notifyUpdateChange(UpdateStatus.DOWNLOAD_ERROR)
            removeUpdate(cleanupLocalOnly = true)
            return
        }

        if (update.fileSize > 0L && file.length() >= update.fileSize) {
            Log.d(TAG, "File already downloaded, starting verification")
            update.status = UpdateStatus.VERIFYING
            verifyUpdateAsync()
            notifyUpdateChange(UpdateStatus.VERIFYING)
            return
        }

        val generation = ++downloadEntry.generation
        val downloadClient = buildDownloadClient(update, file, generation) ?: return
        beginDownload(update, downloadClient, resume = true)
    }

    private fun beginDownload(update: Update, downloadClient: DownloadClient, resume: Boolean) {
        if (downloadEntry.downloadClient == null) {
            downloadEntry.downloadClient = downloadClient
        }
        Utils.setPersistentStatus(appContext, UpdateStatus.Persistent.STARTING_DOWNLOAD)
        update.status = UpdateStatus.STARTING
        notifyUpdateChange(UpdateStatus.STARTING)
        if (resume) {
            downloadClient.resume()
        } else {
            downloadClient.start()
        }
        if (!wakeLock.isHeld) {
            wakeLock.acquire()
        }
    }

    fun setStatus(status: UpdateStatus) {
        downloadEntry.update?.status = status
    }

    fun pauseDownload(): Boolean {
        val update = downloadEntry.update ?: return false
        if (!isDownloading) {
            Log.d(TAG, "Not downloading")
            return false
        }
        Log.d(TAG, "Pausing download")
        downloadEntry.generation++
        downloadEntry.downloadClient?.cancel()
        downloadEntry.downloadClient = null
        update.status = UpdateStatus.PAUSED
        downloadInfo.eta = 0L
        tryReleaseWakelock()
        notifyUpdateChange(UpdateStatus.PAUSED)
        return true
    }

    fun removeUpdate(cleanupLocalOnly: Boolean) {
        downloadEntry.generation++
        downloadEntry.downloadClient?.cancel()
        downloadEntry.downloadClient = null
        resetDownloadInfo()
        tryReleaseWakelock()
        Utils.setPersistentStatus(appContext, UpdateStatus.Persistent.UNKNOWN)
        Utils.cleanupDownloadsDir()
        if (!cleanupLocalOnly) {
            downloadEntry.update = null
        }
    }

    fun removeUpdateAndNotify() {
        removeUpdate(cleanupLocalOnly = false)
        notifyUpdateDelete()
        notifyUpdateChange(UpdateStatus.UNKNOWN)
    }

    private class DownloadEntry {
        @Volatile
        var update: Update? = null
        @Volatile
        var downloadClient: DownloadClient? = null
        @Volatile
        var generation: Long = 0L
        val isValid: Boolean
            get() = update != null
    }

    data class DownloadInfo(
        @Volatile var eta: Long = 0L,
        @Volatile var progress: Int = 0,
    )

    data class InstallInfo(
        @Volatile var progress: Int = 0,
        @Volatile var finalizing: Boolean = false,
    )

    companion object {
        private const val TAG = "UpdaterController"
        private const val MAX_REPORT_INTERVAL_MS = 1_000L
        private const val BROADCAST_DELAY_MS = 500L

        const val ACTION_DOWNLOAD_PROGRESS = "action_download_progress"
        const val ACTION_INSTALL_PROGRESS = "action_install_progress"
        const val ACTION_UPDATE_REMOVED = "action_update_removed"
        const val ACTION_UPDATE_STATUS = "action_update_status_change"
        const val ACTION_NETWORK_UNAVAILABLE = "action_network_unavailable"
        const val EXTRA_STATUS = "extra_status"

        @SuppressLint("StaticFieldLeak")
        private var instance: UpdaterController? = null

        @Synchronized
        fun getInstance(context: Context): UpdaterController =
            instance ?: UpdaterController(context).also { instance = it }
    }
}
