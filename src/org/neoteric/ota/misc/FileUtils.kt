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
package org.neoteric.ota.misc

import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.ReadableByteChannel
import kotlin.math.roundToInt

object FileUtils {

    private const val TAG = "FileUtils"

    @Throws(IOException::class)
    fun copyFile(
        sourceFile: File,
        destFile: File,
        progressCallback: ((Int) -> Unit)? = null,
    ) {
        try {
            FileInputStream(sourceFile).channel.use { sourceChannel ->
                FileOutputStream(destFile).channel.use { destChannel ->
                    val readableChannel: ReadableByteChannel = if (progressCallback != null) {
                        CallbackByteChannel(sourceChannel, sourceFile.length(), progressCallback)
                    } else {
                        sourceChannel
                    }
                    val totalSize = sourceChannel.size()
                    var position = 0L
                    while (position < totalSize) {
                        val transferred = destChannel.transferFrom(
                            readableChannel,
                            position,
                            totalSize - position,
                        )
                        if (transferred <= 0L) break
                        position += transferred
                    }
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "Could not copy file", e)
            if (destFile.exists()) {
                destFile.delete()
            }
            throw e
        }
    }

    private class CallbackByteChannel(
        private val delegate: ReadableByteChannel,
        private val expectedSize: Long,
        private val callback: (Int) -> Unit,
    ) : ReadableByteChannel by delegate {

        private var sizeRead = 0L
        private var lastProgress = -1

        override fun read(dst: ByteBuffer): Int {
            val read = delegate.read(dst)
            if (read > 0) {
                sizeRead += read
                val progress = if (expectedSize > 0) {
                    ((sizeRead * 100.0) / expectedSize).roundToInt().coerceIn(0, 100)
                } else {
                    -1
                }
                if (lastProgress != progress) {
                    lastProgress = progress
                    callback(progress)
                }
            }
            return read
        }
    }
}
