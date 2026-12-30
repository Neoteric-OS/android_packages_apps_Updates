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
package org.neoteric.ota

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import org.neoteric.ota.misc.Constants
import org.neoteric.ota.misc.Utils

class UpdaterReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            ACTION_INSTALL_REBOOT -> Utils.rebootDevice(context)
            Intent.ACTION_BOOT_COMPLETED -> {
                PreferenceManager.getDefaultSharedPreferences(context).edit {
                    remove(Constants.PREF_INSTALLING_AB_ID)
                }
            }
        }
    }

    companion object {
        const val ACTION_INSTALL_REBOOT = "org.neoteric.ota.action.INSTALL_REBOOT"
    }
}
