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
package org.neoteric.ota.model

import java.io.File

data class Update(
    val name: String,
    val downloadId: String,
    val timestamp: Long,
    val version: String,
    val downloadUrl: String = "",
    var fileSize: Long = 0L,
    val hash: String = "",
    var status: UpdateStatus = UpdateStatus.UNKNOWN,
    var file: File? = null,
) {
    val isLocal: Boolean
        get() = downloadId == LOCAL_ID

    companion object {
        const val LOCAL_ID = "local"
    }
}
