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
package org.neoteric.ota.misc

object Constants {
    const val AB_PAYLOAD_BIN_PATH = "payload.bin"
    const val AB_PAYLOAD_PROPERTIES_PATH = "payload_properties.txt"
    const val PREF_METERED_NETWORK_WARNING = "pref_metered_network_warning"
    const val UNCRYPT_FILE_EXT = ".uncrypt"
    const val PROP_BUILD_DATE = "ro.neoteric.date.utc"
    const val PREF_CURRENT_PERSISTENT_STATUS = "current_persistent_status"
    const val PREF_INSTALLING_AB_ID = "installing_ab_id"
    const val DOWNLOAD_PATH = "/data/system_updates/"
    const val USER_AGENT = "org.neoteric.ota"

    internal const val PROP_AB_DEVICE = "ro.build.ab_update"
    internal const val PROP_DEVICE = "ro.neoteric.device"
    internal const val PROP_BUILD_VERSION = "ro.neoteric.version"
    internal const val OTA_URL = "https://raw.githubusercontent.com/Neoteric-OS/OTA/%s/%s/ota.json"
    internal const val CHANGELOG_URL =
        "https://raw.githubusercontent.com/Neoteric-OS/OTA/%s/%s/changelog_%s.txt"
    internal const val CHANGELOG_URL_LOCALE =
        "https://raw.githubusercontent.com/Neoteric-OS/OTA/%s/%s/changelog_%s-%s-r%s.txt"
    internal const val EXPORT_PATH = "Neoteric-OS-Updates/"
}
