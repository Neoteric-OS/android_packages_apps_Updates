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

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import org.json.JSONException
import org.neoteric.ota.controller.ABUpdateInstaller
import org.neoteric.ota.download.DownloadClient
import org.neoteric.ota.misc.Utils
import org.neoteric.ota.model.UpdateStatus
import java.io.File
import java.io.IOException
import java.util.Date
import java.util.UUID

class UpdatesCheckReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            scheduleRepeatingUpdatesCheck(context)
        }

        if (!Utils.isNetworkAvailable(context)) {
            Log.d(TAG, "Network not available, scheduling new check")
            scheduleUpdatesCheck(context)
            return
        }

        val pendingResult = goAsync()
        val json = Utils.getCachedUpdateList(context)
        val jsonNew = File("${json.absolutePath}${UUID.randomUUID()}")
        val callback = object : DownloadClient.DownloadCallback {
            override fun onFailure(cancelled: Boolean) {
                Log.e(TAG, "Could not download updates list, scheduling new check")
                jsonNew.delete()
                scheduleUpdatesCheck(context)
                pendingResult.finish()
            }

            override fun onSuccess() {
                try {
                    if (Utils.checkForNewUpdates(json, jsonNew, fromBoot = true)) {
                        showNotification(context)
                        updateRepeatingUpdatesCheck(context)
                    }
                    jsonNew.renameTo(json)
                    // Clear any one-shot retry alarm scheduled after a previous failure
                    cancelUpdatesCheck(context)
                } catch (e: Exception) {
                    when (e) {
                        is IOException, is JSONException -> {
                            Log.e(TAG, "Could not parse list, scheduling new check", e)
                            jsonNew.delete()
                            scheduleUpdatesCheck(context)
                        }
                        else -> throw e
                    }
                } finally {
                    pendingResult.finish()
                }
            }
        }

        try {
            DownloadClient.create(
                url = Utils.jsonURL,
                destination = jsonNew,
                callback = callback,
            ).start()
        } catch (e: IOException) {
            Log.e(TAG, "Could not fetch list, scheduling new check", e)
            scheduleUpdatesCheck(context)
            pendingResult.finish()
        }
    }

    companion object {
        private const val TAG = "UpdatesCheckReceiver"
        private const val DAILY_CHECK_ACTION = "daily_check_action"
        private const val ONESHOT_CHECK_ACTION = "oneshot_check_action"
        private const val NEW_UPDATES_NOTIFICATION_CHANNEL = "new_updates_notification_channel"
        const val NOTIFICATION_ID = 20

        private fun showNotification(context: Context) {
            if (ABUpdateInstaller.needsReboot() ||
                Utils.getPersistentStatus(context) != UpdateStatus.Persistent.UNKNOWN
            ) {
                return
            }
            val notificationManager = context.getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    NEW_UPDATES_NOTIFICATION_CHANNEL,
                    context.getString(R.string.new_updates_channel_title),
                    NotificationManager.IMPORTANCE_LOW,
                )
            )
            val contentIntent = PendingIntent.getActivity(
                context,
                0,
                Intent(context, UpdatesActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(context, NEW_UPDATES_NOTIFICATION_CHANNEL)
                .setSmallIcon(R.drawable.ic_system_update)
                .setContentIntent(contentIntent)
                .setContentTitle(context.getString(R.string.update_found_notification))
                .setAutoCancel(true)
                .build()
            notificationManager.notify(NOTIFICATION_ID, notification)
        }

        private fun getCheckPendingIntent(context: Context, action: String): PendingIntent {
            val intent = Intent(context, UpdatesCheckReceiver::class.java).setAction(action)
            return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        }

        fun updateRepeatingUpdatesCheck(context: Context) {
            cancelRepeatingUpdatesCheck(context)
            scheduleRepeatingUpdatesCheck(context)
        }

        fun scheduleRepeatingUpdatesCheck(context: Context) {
            val interval = Utils.updateCheckInterval
            val alarmMgr = context.getSystemService(AlarmManager::class.java)
            alarmMgr.setRepeating(
                AlarmManager.RTC,
                System.currentTimeMillis() + interval,
                interval,
                getCheckPendingIntent(context, DAILY_CHECK_ACTION),
            )
            Log.d(TAG, "Setting automatic updates check: ${Date(System.currentTimeMillis() + interval)}")
        }

        fun cancelRepeatingUpdatesCheck(context: Context) {
            context.getSystemService(AlarmManager::class.java)
                .cancel(getCheckPendingIntent(context, DAILY_CHECK_ACTION))
        }

        fun scheduleUpdatesCheck(context: Context) {
            val millisToNextCheck = AlarmManager.INTERVAL_HOUR * 2
            context.getSystemService(AlarmManager::class.java).set(
                AlarmManager.ELAPSED_REALTIME,
                SystemClock.elapsedRealtime() + millisToNextCheck,
                getCheckPendingIntent(context, ONESHOT_CHECK_ACTION),
            )
            Log.d(TAG, "Setting one-shot updates check: ${Date(System.currentTimeMillis() + millisToNextCheck)}")
        }

        fun cancelUpdatesCheck(context: Context) {
            context.getSystemService(AlarmManager::class.java)
                .cancel(getCheckPendingIntent(context, ONESHOT_CHECK_ACTION))
            Log.d(TAG, "Cancelling pending one-shot check")
        }
    }
}
