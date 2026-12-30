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

import android.annotation.SuppressLint
import android.content.Context
import android.os.RecoverySystem
import android.os.SystemClock
import android.util.Log
import org.neoteric.ota.misc.Constants
import org.neoteric.ota.misc.FileUtils
import org.neoteric.ota.misc.Utils
import org.neoteric.ota.model.Update
import org.neoteric.ota.model.UpdateStatus
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

internal class UpdateInstaller private constructor(
    context: Context,
    private val updaterController: UpdaterController,
) {
    private val appContext = context.applicationContext
    private var prepareUpdateThread: Thread? = null

    @Volatile
    private var canCancel = false

    fun install() {
        if (isInstalling()) {
            Log.e(TAG, "Already installing an update")
            return
        }

        val update = updaterController.currentUpdate ?: return
        val file = update.file ?: return
        if (Utils.isEncrypted(appContext, file)) {
            // uncrypt rewrites the file so it can be read without mounting the filesystem
            prepareForUncryptAndInstall(update, file)
        } else {
            installPackage(file)
        }
    }

    private fun installPackage(updateFile: File) {
        try {
            RecoverySystem.installPackage(appContext, updateFile)
        } catch (e: IOException) {
            Log.e(TAG, "Could not install update", e)
            updaterController.setStatus(UpdateStatus.INSTALLATION_FAILED)
            updaterController.notifyUpdateChange(UpdateStatus.INSTALLATION_FAILED)
        }
    }

    @Synchronized
    private fun prepareForUncryptAndInstall(update: Update, sourceFile: File) {
        val uncryptFile = File("${sourceFile.absolutePath}${Constants.UNCRYPT_FILE_EXT}")

        val thread = Thread {
            var lastUpdate = -1L
            var status = UpdateStatus.INSTALLING
            try {
                updaterController.installInfo.apply {
                    progress = 0
                    finalizing = false
                }
                canCancel = true
                FileUtils.copyFile(sourceFile, uncryptFile) { progress ->
                    val now = SystemClock.elapsedRealtime()
                    if (lastUpdate < 0 || now - lastUpdate > PROGRESS_UPDATE_INTERVAL_MS) {
                        updaterController.installInfo.progress = if (progress >= 0) {
                            progress.coerceIn(0, 100)
                        } else {
                            0
                        }
                        updaterController.notifyInstallProgress()
                        lastUpdate = now
                    }
                }
                try {
                    Files.setPosixFilePermissions(
                        uncryptFile.toPath(),
                        setOf(
                            PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.GROUP_READ,
                            PosixFilePermission.OTHERS_READ,
                        ),
                    )
                } catch (_: IOException) {
                }

                canCancel = false
                if (Thread.currentThread().isInterrupted) {
                    status = UpdateStatus.INSTALLATION_FAILED
                    updaterController.setStatus(UpdateStatus.INSTALLATION_FAILED)
                    updaterController.installInfo.progress = 0
                    uncryptFile.delete()
                } else {
                    installPackage(uncryptFile)
                }
            } catch (e: IOException) {
                Log.e(TAG, "Could not copy update", e)
                uncryptFile.delete()
                updaterController.installInfo.progress = 0
                status = UpdateStatus.INSTALLATION_FAILED
                updaterController.setStatus(UpdateStatus.INSTALLATION_FAILED)
            } finally {
                synchronized(this@UpdateInstaller) {
                    canCancel = false
                    prepareUpdateThread = null
                }
                synchronized(Companion) {
                    installingUpdateId = null
                }
                updaterController.notifyUpdateChange(status)
            }
        }

        prepareUpdateThread = thread
        synchronized(Companion) {
            installingUpdateId = update.downloadId
        }
        canCancel = false
        thread.start()

        updaterController.setStatus(UpdateStatus.INSTALLING)
        updaterController.notifyUpdateChange(UpdateStatus.INSTALLING)
    }

    @Synchronized
    fun cancel() {
        if (!canCancel) {
            Log.d(TAG, "Nothing to cancel")
            return
        }
        prepareUpdateThread?.interrupt()
    }

    companion object {
        private const val TAG = "UpdateInstaller"
        private const val PROGRESS_UPDATE_INTERVAL_MS = 500L

        @SuppressLint("StaticFieldLeak")
        private var instance: UpdateInstaller? = null

        private var installingUpdateId: String? = null

        @Synchronized
        fun getInstance(context: Context, updaterController: UpdaterController): UpdateInstaller =
            instance ?: UpdateInstaller(context, updaterController).also { instance = it }

        @Synchronized
        fun isInstalling(): Boolean = installingUpdateId != null
    }
}
