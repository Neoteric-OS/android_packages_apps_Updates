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

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Environment
import android.os.PowerManager
import android.os.SystemProperties
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.storage.StorageManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import org.json.JSONException
import org.json.JSONObject
import org.neoteric.ota.controller.UpdaterService
import org.neoteric.ota.model.Update
import org.neoteric.ota.model.UpdateStatus
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.util.Locale
import java.util.zip.ZipFile

object Utils {

    private const val TAG = "Utils"
    private const val ZIP_FIXED_HEADER_SIZE = 30
    private val SIZE_UNITS = arrayOf("B", "kB", "MB", "GB", "TB", "PB")

    val downloadPath: File
        get() = File(Constants.DOWNLOAD_PATH)

    val exportPath: File
        get() = File(Environment.getExternalStorageDirectory(), Constants.EXPORT_PATH).apply {
            if (!isDirectory && (exists() || !mkdirs())) {
                throw RuntimeException("Could not create directory")
            }
        }

    fun getCachedUpdateList(context: Context): File = File(context.cacheDir, "updates.json")

    private fun parseJsonUpdate(obj: JSONObject): Update = Update(
        timestamp = obj.getLong("date"),
        name = obj.getString("filename"),
        downloadId = obj.getString("id"),
        fileSize = obj.getLong("filesize"),
        downloadUrl = obj.getString("url"),
        version = obj.getString("version"),
        hash = obj.getString("md5"),
    )

    fun isCompatible(update: Update): Boolean {
        if (compareVersions(update.version, version) < 0) {
            Log.d(
                TAG,
                "${update.name} with version ${update.version} is older than current Android version $version"
            )
            return false
        }
        if (update.timestamp <= buildDate) {
            Log.d(
                TAG,
                "${update.name} with timestamp ${update.timestamp} is older than/equal to the current build $buildDate"
            )
            return false
        }
        return true
    }

    private fun compareVersions(a: String, b: String): Int {
        val partsA = a.split('.')
        val partsB = b.split('.')
        val maxLen = maxOf(partsA.size, partsB.size)
        for (i in 0 until maxLen) {
            val partA = partsA.getOrNull(i) ?: "0"
            val partB = partsB.getOrNull(i) ?: "0"
            val numA = partA.toIntOrNull()
            val numB = partB.toIntOrNull()
            val cmp = if (numA != null && numB != null) {
                numA.compareTo(numB)
            } else {
                partA.compareTo(partB)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }

    fun canInstall(update: Update): Boolean =
        update.isLocal || (update.timestamp > buildDate && update.version.equals(version, ignoreCase = true))

    @Throws(IOException::class, JSONException::class)
    fun parseJson(file: File, compatibleOnly: Boolean): Update? {
        val obj = JSONObject(file.readText(Charsets.UTF_8))
        return try {
            val update = parseJsonUpdate(obj)
            if (!compatibleOnly || isCompatible(update)) {
                update
            } else {
                Log.d(TAG, "Ignoring incompatible update ${update.name}")
                null
            }
        } catch (e: JSONException) {
            Log.e(TAG, "Could not parse update object", e)
            null
        }
    }

    private val buildDate: Long
        get() = SystemProperties.getLong(Constants.PROP_BUILD_DATE, 0L)

    val version: String
        get() = SystemProperties.get(Constants.PROP_BUILD_VERSION)

    val device: String
        get() = SystemProperties.get(Constants.PROP_DEVICE)

    val jsonURL: String
        get() = String.format(Locale.US, Constants.OTA_URL, version, device)

    fun getChangelog(context: Context, unixTimestamp: Long): String {
        val localizedUrl = getChangelogURL(context, unixTimestamp)
        if (localizedUrl != null) {
            val localizedChangelog = readChangelogFromUrl(localizedUrl)
            if (localizedChangelog.isNotEmpty()) {
                return localizedChangelog
            }
        }
        return readChangelogFromUrl(getChangelogURL(unixTimestamp))
    }

    private fun getChangelogURL(unixTimestamp: Long): String = String.format(
        Locale.US,
        Constants.CHANGELOG_URL,
        version,
        device,
        StringGenerator.getChangelogDate(unixTimestamp),
    )

    private fun getChangelogURL(context: Context, unixTimestamp: Long): String? {
        val locale = context.resources.configuration.locales[0] ?: Locale.getDefault()
        if (locale.country.isEmpty()) return null
        return String.format(
            Locale.US,
            Constants.CHANGELOG_URL_LOCALE,
            version,
            device,
            StringGenerator.getChangelogDate(unixTimestamp),
            locale.language,
            locale.country,
        )
    }

    fun triggerUpdate(context: Context) {
        val intent = Intent(context, UpdaterService::class.java).apply {
            action = UpdaterService.ACTION_INSTALL_UPDATE
        }
        context.startService(intent)
    }

    fun rebootDevice(context: Context) {
        context.getSystemService(PowerManager::class.java)?.reboot(null)
    }

    fun isNetworkAvailable(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val capabilities = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_USB) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
    }

    fun isNetworkMetered(context: Context): Boolean =
        context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true

    @Throws(IOException::class, JSONException::class)
    fun checkForNewUpdates(oldJson: File, newJson: File, fromBoot: Boolean): Boolean {
        if (!oldJson.exists() || fromBoot) {
            return parseJson(newJson, compatibleOnly = true) != null
        }
        val oldUpdate = parseJson(oldJson, compatibleOnly = true)
        val newUpdate = parseJson(newJson, compatibleOnly = true)
        if (newUpdate == null) {
            return false
        }
        return oldUpdate?.downloadId != newUpdate.downloadId
    }

    fun getZipEntryOffset(zipFile: ZipFile, entryPath: String): Long {
        // Each local file header is (30 + n + m) bytes:
        // 'n' is the file name byte length, 'm' is the extra field length.
        var offset = 0L
        val entries = zipFile.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            val nameLength = entry.name.toByteArray(Charsets.UTF_8).size
            val extraLength = entry.extra?.size ?: 0
            offset += ZIP_FIXED_HEADER_SIZE + nameLength + extraLength
            if (entry.name == entryPath) {
                return offset
            }
            offset += entry.compressedSize
        }
        Log.e(TAG, "Entry $entryPath not found")
        throw IllegalArgumentException("The given entry was not found")
    }

    fun cleanupDownloadsDir() {
        val dir = downloadPath
        Log.d(TAG, "Cleaning $dir")
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { file ->
            Log.d(TAG, "Deleting ${file.absolutePath}")
            try {
                file.delete()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete ${file.absolutePath}", e)
            }
        }
    }

    val isABDevice: Boolean
        get() = SystemProperties.getBoolean(Constants.PROP_AB_DEVICE, false)

    fun isEncrypted(context: Context, file: File): Boolean =
        context.getSystemService(StorageManager::class.java)?.isEncrypted(file) == true

    val updateCheckInterval: Long
        get() = AlarmManager.INTERVAL_DAY

    fun calculateMD5(updateFile: File): String? {
        val digest = try {
            MessageDigest.getInstance("MD5")
        } catch (e: NoSuchAlgorithmException) {
            Log.e(TAG, "Exception while getting digest", e)
            return null
        }

        return try {
            updateFile.inputStream().use { input ->
                val buffer = ByteArray(8192)
                var read: Int
                while (input.read(buffer).also { read = it } > 0) {
                    digest.update(buffer, 0, read)
                }
            }
            BigInteger(1, digest.digest()).toString(16).padStart(32, '0')
        } catch (e: IOException) {
            Log.e(TAG, "Unable to process file for MD5", e)
            null
        }
    }

    @SuppressLint("DefaultLocale")
    fun readableFileSize(size: Long): String {
        var result = size.coerceAtLeast(0L).toDouble()
        var unitIndex = 0
        while (result >= 1024.0 && unitIndex < SIZE_UNITS.lastIndex) {
            result /= 1024.0
            unitIndex++
        }
        val unit = SIZE_UNITS[unitIndex]
        return if (unit == "B" || unit == "kB" || unit == "MB") {
            String.format("%d %s", result.toInt(), unit)
        } else {
            String.format("%01.2f %s", result, unit)
        }
    }

    fun getPersistentStatus(context: Context): Int =
        PreferenceManager.getDefaultSharedPreferences(context)
            .getInt(Constants.PREF_CURRENT_PERSISTENT_STATUS, UpdateStatus.Persistent.UNKNOWN)

    fun setPersistentStatus(context: Context, status: Int) {
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit(commit = true) {
                putInt(Constants.PREF_CURRENT_PERSISTENT_STATUS, status)
            }
    }

    fun doHapticFeedback(context: Context, vibrator: Vibrator?) {
        if (vibrator != null &&
            Settings.System.getInt(
                context.contentResolver,
                Settings.System.HAPTIC_FEEDBACK_ENABLED,
                1,
            ) != 0
        ) {
            vibrator.vibrate(VibrationEffect.get(VibrationEffect.EFFECT_CLICK))
        }
    }

    fun readChangelogFromUrl(url: String): String {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                setRequestProperty("User-Agent", Constants.USER_AGENT)
                connectTimeout = 3_000
                readTimeout = 5_000
                connect()
            }
            if (connection.responseCode !in 200..299) {
                return ""
            }
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().trimEnd('\r', '\n') }
        } catch (e: Exception) {
            ""
        } finally {
            connection?.disconnect()
        }
    }
}
