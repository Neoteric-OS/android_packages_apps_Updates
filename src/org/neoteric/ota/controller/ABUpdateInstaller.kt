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
import android.os.UpdateEngine
import android.os.UpdateEngineCallback
import android.util.Log
import androidx.core.content.edit
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import androidx.preference.PreferenceManager
import org.neoteric.ota.misc.Constants
import org.neoteric.ota.misc.Utils
import org.neoteric.ota.model.UpdateStatus
import java.io.IOException
import java.util.zip.ZipFile
import kotlin.math.roundToInt

class ABUpdateInstaller private constructor(
    context: Context,
    private val updaterController: UpdaterController,
) {
    private val appContext = context.applicationContext
    private val broadcastManager = LocalBroadcastManager.getInstance(appContext)
    private val updateEngine = UpdateEngine()
    private var bound = false

    private val updateEngineCallback = object : UpdateEngineCallback() {
        override fun onStatusUpdate(status: Int, percent: Float) {
            val isOperationInProgress = status != UpdateEngine.UpdateStatusConstants.UPDATED_NEED_REBOOT &&
                status != UpdateEngine.UpdateStatusConstants.IDLE
            var update = updaterController.currentUpdate
            if (isOperationInProgress && update == null) {
                Log.d(TAG, "There's an installation running, waiting before getting info")
                for (i in 0..10) {
                    try {
                        Thread.sleep(1_000L)
                    } catch (_: InterruptedException) {
                    }
                    update = updaterController.currentUpdate
                    if (update != null) {
                        Log.d(TAG, "Update found!")
                        break
                    }
                }
            }

            if (update == null) {
                when (status) {
                    UpdateEngine.UpdateStatusConstants.UPDATED_NEED_REBOOT -> {
                        Log.d(TAG, "Pending reboot found")
                        resetInstallInfo()
                        installationDone(needsReboot = true)
                    }
                    UpdateEngine.UpdateStatusConstants.DOWNLOADING,
                    UpdateEngine.UpdateStatusConstants.FINALIZING,
                    -> {
                        updaterController.installInfo.apply {
                            progress = (percent * 100).roundToInt().coerceIn(0, 100)
                            finalizing = status == UpdateEngine.UpdateStatusConstants.FINALIZING
                        }
                        updaterController.notifyInstallProgress()
                    }
                    UpdateEngine.UpdateStatusConstants.IDLE -> {
                        // Service restarted assuming installation was active, but it is idle
                        resetInstallInfo()
                        installationDone(needsReboot = false)
                    }
                }
                return
            }

            when (status) {
                UpdateEngine.UpdateStatusConstants.DOWNLOADING,
                UpdateEngine.UpdateStatusConstants.FINALIZING,
                -> {
                    if (update.status != UpdateStatus.INSTALLING) {
                        updaterController.setStatus(UpdateStatus.INSTALLING)
                        updaterController.notifyUpdateChange(UpdateStatus.INSTALLING)
                    }
                    updaterController.installInfo.apply {
                        progress = (percent * 100).roundToInt().coerceIn(0, 100)
                        finalizing = status == UpdateEngine.UpdateStatusConstants.FINALIZING
                    }
                    updaterController.notifyInstallProgress()
                }
                UpdateEngine.UpdateStatusConstants.UPDATED_NEED_REBOOT -> {
                    installationDone(needsReboot = true)
                    resetInstallInfo()
                    updaterController.removeUpdate(cleanupLocalOnly = false)
                }
                UpdateEngine.UpdateStatusConstants.IDLE -> {
                    // Service restarted assuming installation was active, but it is idle
                    resetInstallInfo()
                    installationDone(needsReboot = false)
                }
            }
        }

        override fun onPayloadApplicationComplete(errorCode: Int) {
            if (errorCode != UpdateEngine.ErrorCodeConstants.SUCCESS) {
                Utils.setPersistentStatus(appContext, UpdateStatus.Persistent.UNKNOWN)
                installationDone(needsReboot = false)
                resetInstallInfo()
                updaterController.setStatus(UpdateStatus.INSTALLATION_FAILED)
                updaterController.notifyUpdateChange(UpdateStatus.INSTALLATION_FAILED)
            }
        }
    }

    fun install() {
        if (isInstallingUpdate(appContext)) {
            Log.e(TAG, "Already installing an update")
            return
        }

        val currentUpdate = updaterController.currentUpdate
        val file = currentUpdate?.file
        if (currentUpdate == null || file == null || !file.exists()) {
            Log.e(TAG, "The given update doesn't exist")
            failInstallation()
            return
        }

        val prefs = PreferenceManager.getDefaultSharedPreferences(appContext)
        prefs.edit { putString(Constants.PREF_INSTALLING_AB_ID, currentUpdate.downloadId) }

        val offset: Long
        val headerKeyValuePairs: Array<String>
        try {
            ZipFile(file).use { zipFile ->
                offset = Utils.getZipEntryOffset(zipFile, Constants.AB_PAYLOAD_BIN_PATH)
                val payloadPropEntry = zipFile.getEntry(Constants.AB_PAYLOAD_PROPERTIES_PATH)
                    ?: throw IOException("Missing ${Constants.AB_PAYLOAD_PROPERTIES_PATH}")
                headerKeyValuePairs = zipFile.getInputStream(payloadPropEntry)
                    .bufferedReader()
                    .use { it.readLines() }
                    .toTypedArray()
            }
        } catch (e: Exception) {
            when (e) {
                is IOException, is IllegalArgumentException -> {
                    Log.e(TAG, "Could not prepare $file", e)
                    prefs.edit { remove(Constants.PREF_INSTALLING_AB_ID) }
                    failInstallation()
                    return
                }
                else -> throw e
            }
        }

        if (!bindUpdateEngine()) {
            Log.e(TAG, "Could not bind")
            prefs.edit { remove(Constants.PREF_INSTALLING_AB_ID) }
            failInstallation()
            return
        }

        resetInstallInfo()
        updaterController.setStatus(UpdateStatus.INSTALLING)
        updaterController.notifyUpdateChange(UpdateStatus.INSTALLING)

        Thread {
            try {
                updateEngine.applyPayload("file://${file.absolutePath}", offset, 0, headerKeyValuePairs)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to apply payload", e)
                installationDone(needsReboot = false)
                failInstallation()
            }
        }.start()
    }

    fun reconnect() {
        if (!bindUpdateEngine()) {
            Log.e(TAG, "Could not bind")
        }
    }

    @Synchronized
    private fun bindUpdateEngine(): Boolean {
        if (bound) return true
        bound = try {
            updateEngine.bind(updateEngineCallback)
        } catch (e: NullPointerException) {
            Log.e(TAG, "Failed to bind", e)
            false
        }
        return bound
    }

    private fun resetInstallInfo() {
        updaterController.installInfo.apply {
            progress = 0
            finalizing = false
        }
    }

    private fun failInstallation() {
        resetInstallInfo()
        updaterController.setStatus(UpdateStatus.INSTALLATION_FAILED)
        updaterController.notifyUpdateChange(UpdateStatus.INSTALLATION_FAILED)
    }

    private fun installationDone(needsReboot: Boolean) {
        PreferenceManager.getDefaultSharedPreferences(appContext).edit {
            remove(Constants.PREF_INSTALLING_AB_ID)
        }
        if (needsReboot) {
            synchronized(Companion) {
                sNeedsReboot = true
            }
            broadcastManager.sendBroadcast(Intent(ACTION_RESTART_PENDING))
            Utils.cleanupDownloadsDir()
        }
    }

    companion object {
        private const val TAG = "ABUpdateInstaller"
        const val ACTION_RESTART_PENDING = "action_restart_pending"

        @SuppressLint("StaticFieldLeak")
        private var instance: ABUpdateInstaller? = null

        @Volatile
        private var sNeedsReboot = false

        @Synchronized
        fun getInstance(context: Context, updaterController: UpdaterController): ABUpdateInstaller =
            instance ?: ABUpdateInstaller(context, updaterController).also { instance = it }

        @Synchronized
        fun needsReboot(): Boolean = sNeedsReboot

        @Synchronized
        fun isInstallingUpdate(context: Context): Boolean {
            if (needsReboot()) return true
            return PreferenceManager.getDefaultSharedPreferences(context)
                .getString(Constants.PREF_INSTALLING_AB_ID, null) != null
        }
    }
}
