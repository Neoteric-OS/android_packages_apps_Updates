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

import android.os.SystemClock
import android.util.Log
import org.neoteric.ota.misc.Constants
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.PriorityQueue

class HttpURLConnectionClient @Throws(IOException::class) internal constructor(
    url: String,
    private val destination: File,
    private val progressListener: DownloadClient.ProgressListener?,
    private val callback: DownloadClient.DownloadCallback,
    private val useDuplicateLinks: Boolean,
) : DownloadClient {

    private var client: HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).also {
        it.setRequestProperty("User-Agent", Constants.USER_AGENT)
        it.connectTimeout = CONNECT_TIMEOUT_MS
        it.readTimeout = READ_TIMEOUT_MS
    }

    @Volatile
    private var downloadThread: DownloadThread? = null

    @Volatile
    private var cancelled = false

    override fun start() {
        if (downloadThread != null) {
            Log.e(TAG, "Already downloading")
            return
        }
        startDownload(resume = false)
    }

    override fun resume() {
        if (downloadThread != null) {
            Log.e(TAG, "Already downloading")
            return
        }
        if (!destination.exists()) {
            callback.onFailure(cancelled = false)
            return
        }
        client.setRequestProperty("Range", "bytes=${destination.length()}-")
        startDownload(resume = true)
    }

    override fun cancel() {
        val thread = downloadThread
        if (thread == null) {
            Log.e(TAG, "Not downloading")
            return
        }
        cancelled = true
        thread.interrupt()
        downloadThread = null
    }

    private fun startDownload(resume: Boolean) {
        if (downloadThread != null) {
            Log.wtf(TAG, "Already downloading")
            return
        }
        downloadThread = DownloadThread(resume).also { it.start() }
    }

    private data class DuplicateLink(val url: String, val priority: Int)

    private inner class DownloadThread(private val resume: Boolean) : Thread() {

        private var totalBytes = 0L
        private var totalBytesRead = 0L
        private var curSampleBytes = 0L
        private var lastMillis = 0L
        private var speed = -1L
        private var eta = -1L

        private fun calculateSpeed(justResumed: Boolean) {
            val millis = SystemClock.elapsedRealtime()
            if (justResumed) {
                lastMillis = millis
                speed = -1L
                curSampleBytes = totalBytesRead
                return
            }
            val delta = millis - lastMillis
            if (delta > SPEED_SAMPLE_INTERVAL_MS) {
                val curSpeed = ((totalBytesRead - curSampleBytes) * 1_000L) / delta
                speed = if (speed == -1L) curSpeed else ((speed * 3L) + curSpeed) / 4L
                lastMillis = millis
                curSampleBytes = totalBytesRead
            }
        }

        private fun calculateEta() {
            eta = if (speed > 0 && totalBytes > totalBytesRead) {
                (totalBytes - totalBytesRead) / speed
            } else {
                -1L
            }
        }

        @Throws(IOException::class)
        private fun changeClientUrl(newUrl: URL) {
            val range = client.getRequestProperty("Range")
            client.disconnect()
            client = (newUrl.openConnection() as HttpURLConnection).apply {
                setRequestProperty("User-Agent", Constants.USER_AGENT)
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                if (range != null) {
                    setRequestProperty("Range", range)
                }
            }
        }

        @Throws(IOException::class)
        private fun handleDuplicateLinks() {
            val protocol = client.url.protocol
            val duplicates = PriorityQueue<DuplicateLink>(compareBy { it.priority })

            for ((headerName, values) in client.headerFields) {
                if (!"Link".equals(headerName, ignoreCase = true)) continue
                for (field in values) {
                    val match = DUPLICATE_LINK_REGEX.matchEntire(field)
                    if (match != null) {
                        val linkUrl = match.groupValues[1]
                        val priority = match.groupValues[2].toIntOrNull() ?: DEFAULT_LINK_PRIORITY
                        duplicates.add(DuplicateLink(linkUrl, priority))
                        Log.d(TAG, "Adding duplicate link $linkUrl")
                    } else {
                        Log.d(TAG, "Ignoring link $field")
                    }
                }
            }

            var newUrl = client.getHeaderField("Location") ?: duplicates.poll()?.url
                ?: throw IOException("Missing redirect Location header")
            while (true) {
                try {
                    val url = URL(client.url, newUrl)
                    if (url.protocol != protocol) {
                        throw IOException("Protocol changes are not allowed")
                    }
                    Log.d(TAG, "Downloading from $url")
                    changeClientUrl(url)
                    client.connectTimeout = DUPLICATE_CONNECT_TIMEOUT_MS
                    client.connect()
                    if (!isSuccessCode(client.responseCode)) {
                        throw IOException("Server replied with ${client.responseCode}")
                    }
                    return
                } catch (e: IOException) {
                    val nextLink = duplicates.poll() ?: throw e
                    newUrl = nextLink.url
                    Log.e(TAG, "Using duplicate link ${nextLink.url}", e)
                }
            }
        }

        override fun run() {
            var justResumed = false
            try {
                client.instanceFollowRedirects = !useDuplicateLinks
                client.connect()
                var responseCode = client.responseCode

                if (useDuplicateLinks && isRedirectCode(responseCode)) {
                    handleDuplicateLinks()
                    responseCode = client.responseCode
                }

                if (resume && isPartialContentCode(responseCode)) {
                    justResumed = true
                    totalBytesRead = destination.length()
                    Log.d(TAG, "The server fulfilled the partial content request")
                } else if (resume || !isSuccessCode(responseCode)) {
                    Log.e(TAG, "The server replied with code $responseCode")
                    callback.onFailure(cancelled || isInterrupted)
                    return
                }

                callback.onResponse { name -> client.getHeaderField(name) }

                client.inputStream.use { inputStream ->
                    FileOutputStream(destination, resume).use { outputStream ->
                        val contentLength = client.contentLengthLong
                        totalBytes = if (contentLength >= 0L) contentLength + totalBytesRead else -1L
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (!cancelled && !isInterrupted) {
                            val count = inputStream.read(buffer)
                            if (count <= 0) break
                            outputStream.write(buffer, 0, count)
                            totalBytesRead += count
                            calculateSpeed(justResumed)
                            calculateEta()
                            justResumed = false
                            progressListener?.update(totalBytesRead, totalBytes, speed, eta)
                        }
                        outputStream.flush()

                        if (cancelled || isInterrupted) {
                            callback.onFailure(cancelled = true)
                        } else {
                            progressListener?.update(totalBytesRead, totalBytes, speed, eta)
                            callback.onSuccess()
                        }
                    }
                }
            } catch (e: IOException) {
                Log.e(TAG, "Error downloading file", e)
                callback.onFailure(cancelled || isInterrupted)
            } finally {
                client.disconnect()
            }
        }
    }

    companion object {
        private const val TAG = "HttpURLConnectionClient"
        private const val BUFFER_SIZE = 8192
        private const val SPEED_SAMPLE_INTERVAL_MS = 500L
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val DUPLICATE_CONNECT_TIMEOUT_MS = 5_000
        private const val DEFAULT_LINK_PRIORITY = 999_999

        // RFC 6249 / RFC 5988 Section 5
        private val DUPLICATE_LINK_REGEX =
            Regex("(?i)<(.+)>\\s*;\\s*rel=duplicate(?:.*pri=([0-9]+).*|.*)?")

        private fun isSuccessCode(statusCode: Int): Boolean = statusCode in 200..299
        private fun isRedirectCode(statusCode: Int): Boolean = statusCode in 300..399
        private fun isPartialContentCode(statusCode: Int): Boolean = statusCode == 206
    }
}
