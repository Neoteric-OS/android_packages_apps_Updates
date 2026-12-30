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
package org.neoteric.ota.download

import java.io.File
import java.io.IOException

interface DownloadClient {

    /**
     * Start the download. Has no effect if already started.
     */
    fun start()

    /**
     * Resume the download from the existing partial file.
     * Calls [DownloadCallback.onFailure] if the server cannot fulfill partial content.
     */
    fun resume()

    /**
     * Cancel the ongoing download. Has no effect if not downloading.
     */
    fun cancel()

    interface DownloadCallback {
        fun onResponse(headers: Headers) {}
        fun onSuccess()
        fun onFailure(cancelled: Boolean)
    }

    fun interface ProgressListener {
        fun update(bytesRead: Long, contentLength: Long, speed: Long, eta: Long)
    }

    fun interface Headers {
        fun get(name: String): String?
    }

    companion object {
        @Throws(IOException::class)
        fun create(
            url: String,
            destination: File,
            callback: DownloadCallback,
            progressListener: ProgressListener? = null,
            useDuplicateLinks: Boolean = false,
        ): DownloadClient = HttpURLConnectionClient(
            url = url,
            destination = destination,
            progressListener = progressListener,
            callback = callback,
            useDuplicateLinks = useDuplicateLinks,
        )
    }
}
