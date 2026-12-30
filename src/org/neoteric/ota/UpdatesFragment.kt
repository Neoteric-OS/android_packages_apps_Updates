/*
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

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.RecoverySystem
import android.provider.OpenableColumns.DISPLAY_NAME
import android.util.Log
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.view.ContextThemeWrapper
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import com.android.settingslib.widget.SettingsBasePreferenceFragment
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.neoteric.ota.controller.UpdaterController
import org.neoteric.ota.misc.Utils
import org.neoteric.ota.model.Update
import org.neoteric.ota.model.UpdateStatus
import org.neoteric.ota.prefs.ChangelogPreference
import org.neoteric.ota.prefs.UpdaterCardPreference
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

class UpdatesFragment : SettingsBasePreferenceFragment() {

    interface UpdateListener {
        fun addedUpdate()
        fun importDisabled()
        fun importFailed()
    }

    private data class DeviceInfo(
        val maintainerName: String?,
        val maintainerLink: String?,
        val donateLink: String?,
        val groupLink: String?,
    )

    private var listener: UpdateListener? = null
    private lateinit var updaterController: UpdaterController

    private var updaterPref: UpdaterCardPreference? = null
    private var changelogPref: ChangelogPreference? = null
    private var updaterPrefCategory: PreferenceCategory? = null

    private var localUpdateCard: Preference? = null
    private var maintainerCard: Preference? = null
    private var donateCard: Preference? = null
    private var groupCard: Preference? = null

    private var deviceInfo: DeviceInfo? = null
    private var importJob: Job? = null
    private var changelogJob: Job? = null

    @Suppress("DEPRECATION")
    private var importDialog: ProgressDialog? = null

    private val openDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                startLocalImport(uri)
            }
        }

    override fun onAttach(context: Context) {
        super.onAttach(context)
        listener = context as? UpdateListener
    }

    override fun onDetach() {
        listener = null
        super.onDetach()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        updaterController = UpdaterController.getInstance(requireContext())
        deviceInfo = resolveDeviceInfo()
        super.onCreate(savedInstanceState)
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.updates_prefs, rootKey)

        updaterPref = findPreference(KEY_UPDATER_PREF)
        updaterPrefCategory = findPreference(KEY_UPDATER_CATEGORY)
        localUpdateCard = findPreference(KEY_LOCAL_UPDATE)
        maintainerCard = findPreference(KEY_MAINTAINER)
        donateCard = findPreference(KEY_DONATE)
        groupCard = findPreference(KEY_GROUP)

        hideUpdaterPref()
        setupCardPreferences()
    }

    override fun onDestroyView() {
        dismissImportDialog()
        super.onDestroyView()
    }

    fun refreshUpdaterPref() {
        updaterPref?.notifyUpdateChanged()
    }

    fun showChangelog(show: Boolean) {
        changelogJob?.cancel()
        changelogJob = null

        if (!show) {
            changelogPref?.let { updaterPrefCategory?.removePreference(it) }
            changelogPref = null
            return
        }

        val currentUpdate = updaterController.currentUpdate
        if (currentUpdate == null) {
            showSnackbar(R.string.snack_no_updates_found, Snackbar.LENGTH_SHORT)
            return
        }

        val ctx = context ?: return
        if (view == null) return
        if (!Utils.isNetworkAvailable(ctx)) {
            showSnackbar(R.string.fetch_changelog_failed, Snackbar.LENGTH_LONG)
            return
        }

        changelogJob = viewLifecycleOwner.lifecycleScope.launch {
            val changelog = withContext(Dispatchers.IO) {
                Utils.getChangelog(ctx, currentUpdate.timestamp)
            }
            val currentContext = context ?: return@launch
            if (changelog.isNotEmpty()) {
                val category = updaterPrefCategory
                if (category != null && changelogPref == null) {
                    changelogPref = ChangelogPreference(currentContext).apply {
                        key = KEY_CHANGELOG
                        setTitle(R.string.fetch_changelog_title)
                    }.also { category.addPreference(it) }
                }
                changelogPref?.summary = changelog
            } else {
                showSnackbar(R.string.fetch_changelog_failed, Snackbar.LENGTH_LONG)
            }
        }
    }

    fun hideUpdaterPref() {
        updaterPref?.isVisible = false
        updaterPrefCategory?.isVisible = false
    }

    fun showUpdaterPref() {
        val noNewUpdatesView = activity?.findViewById<View>(R.id.no_new_updates_view)
        if (noNewUpdatesView?.visibility == View.VISIBLE) {
            hideUpdaterPref()
            return
        }

        val update = updaterController.currentUpdate
        if (update != null &&
            update.status != UpdateStatus.INSTALLATION_FAILED &&
            update.status != UpdateStatus.DELETED
        ) {
            updaterPrefCategory?.isVisible = true
            updaterPref?.isVisible = true
        } else {
            hideUpdaterPref()
        }
    }

    fun setDownloadId(downloadId: String) {
        updaterPref?.setDownloadId(downloadId)
    }

    @Suppress("DEPRECATION")
    private fun startLocalImport(uri: Uri) {
        val ctx = context ?: return
        val fileName = ctx.contentResolver.query(uri, arrayOf(DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            } ?: return

        dismissImportDialog()
        importDialog = ProgressDialog(
            ContextThemeWrapper(ctx, R.style.AppTheme_AlertDialogStyle)
        ).apply {
            setTitle(getString(R.string.local_update_title))
            setMessage(getString(R.string.local_update_import_progress))
            isIndeterminate = true
            setCancelable(false)
            show()
        }

        importJob?.cancel()
        importJob = viewLifecycleOwner.lifecycleScope.launch {
            var importedFile: File? = null
            try {
                val update = withContext(Dispatchers.IO) {
                    val file = importFile(ctx, uri, fileName)
                    importedFile = file
                    verifyPackage(file)
                    buildLocalUpdate(file, file.name).also {
                        Utils.setPersistentStatus(ctx, UpdateStatus.Persistent.VERIFIED)
                        updaterController.addUpdate(it)
                    }
                }
                dismissImportDialog()
                val currentContext = context ?: return@launch

                val deleteUpdate = {
                    updaterController.removeUpdate(cleanupLocalOnly = false)
                    hideUpdaterPref()
                }

                AlertDialog.Builder(currentContext, R.style.AppTheme_AlertDialogStyle)
                    .setTitle(R.string.local_update_title)
                    .setMessage(getString(R.string.local_update_import_success, update.name))
                    .setPositiveButton(R.string.local_update_import_install) { _, _ ->
                        listener?.addedUpdate()
                    }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> deleteUpdate() }
                    .setOnCancelListener { deleteUpdate() }
                    .show()
            } catch (e: CancellationException) {
                importedFile?.delete()
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to import update package", e)
                importedFile?.delete()
                dismissImportDialog()
                listener?.importFailed()
            }
        }
    }

    private fun dismissImportDialog() {
        importDialog?.let {
            if (it.isShowing) it.dismiss()
        }
        importDialog = null
    }

    private fun buildLocalUpdate(file: File, fileName: String): Update {
        val timestamp = TIMESTAMP_REGEX.find(fileName)?.value?.let { timeStr ->
            runCatching { Instant.from(LOCAL_TIMESTAMP_FORMATTER.parse(timeStr)).epochSecond }.getOrNull()
        } ?: Instant.now().epochSecond

        return Update(
            name = fileName,
            file = file,
            fileSize = file.length(),
            downloadId = Update.LOCAL_ID,
            timestamp = timestamp,
            status = UpdateStatus.VERIFIED,
            version = Utils.version,
        )
    }

    @SuppressLint("SetWorldReadable")
    @Throws(IOException::class)
    private fun importFile(context: Context, uri: Uri, fileName: String): File {
        val downloadDir = Utils.downloadPath
        if (!downloadDir.exists()) {
            downloadDir.mkdirs()
        }
        val safeName = File(fileName).name
        val outFile = File(downloadDir, safeName)
        if (outFile.exists()) {
            outFile.delete()
        }
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IOException("Failed to obtain fileDescriptor")

        descriptor.use { pfd ->
            FileInputStream(pfd.fileDescriptor).use { input ->
                FileOutputStream(outFile).use { output ->
                    input.copyTo(output, bufferSize = 8192)
                    output.flush()
                }
            }
        }

        outFile.setReadable(true, false)
        return outFile
    }

    private fun verifyPackage(file: File) {
        try {
            RecoverySystem.verifyPackage(file, null, null)
        } catch (e: Exception) {
            if (file.exists()) {
                file.delete()
                throw IOException("Verification failed, file has been deleted", e)
            }
            throw e
        }
    }

    private fun resolveDeviceInfo(): DeviceInfo? {
        val ctx = context ?: return null
        val device = Utils.device
        if (device.isEmpty()) return null

        val res = ctx.resources
        val devices = res.getStringArray(R.array.config_device_list)
        val index = devices.indexOf(device)
        if (index < 0) return null

        return DeviceInfo(
            maintainerName = res.getStringArray(R.array.config_maintainer_name_list).getOrNull(index),
            maintainerLink = res.getStringArray(R.array.config_maintainer_link_list).getOrNull(index),
            donateLink = res.getStringArray(R.array.config_donate_list).getOrNull(index),
            groupLink = res.getStringArray(R.array.config_group_list).getOrNull(index),
        )
    }

    private fun setupCardPreferences() {
        localUpdateCard?.setOnPreferenceClickListener {
            if (updaterController.isInstallingUpdate ||
                updaterController.isDownloading ||
                updaterController.isVerifyingUpdate
            ) {
                listener?.importDisabled()
            } else {
                openDocumentLauncher.launch(arrayOf(MIME_ZIP))
            }
            true
        }

        val info = deviceInfo
        if (info != null) {
            maintainerCard?.apply {
                isEnabled = true
                info.maintainerName?.takeIf { it.isNotBlank() }?.let { summary = it }
                info.maintainerLink?.takeIf { it.isNotBlank() }?.let { url ->
                    setOnPreferenceClickListener {
                        openUrl(url)
                        true
                    }
                }
            }
            donateCard?.apply {
                isEnabled = true
                info.donateLink?.takeIf { it.isNotBlank() }?.let { url ->
                    setOnPreferenceClickListener {
                        openUrl(url)
                        true
                    }
                }
            }
            groupCard?.apply {
                isEnabled = true
                info.groupLink?.takeIf { it.isNotBlank() }?.let { url ->
                    setOnPreferenceClickListener {
                        openUrl(url)
                        true
                    }
                }
            }
        } else {
            maintainerCard?.apply {
                setSummary(R.string.maintainer_info_unknown)
                isEnabled = false
            }
            donateCard?.isEnabled = false
            groupCard?.isEnabled = false
        }
    }

    private fun showSnackbar(stringId: Int, duration: Int) {
        val anchor = activity?.findViewById<View>(R.id.main_container) ?: return
        Snackbar.make(anchor, stringId, duration).show()
    }

    private fun openUrl(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (_: Exception) {
            showSnackbar(R.string.error_open_url, Snackbar.LENGTH_SHORT)
        }
    }

    companion object {
        private const val TAG = "UpdatesFragment"
        private const val MIME_ZIP = "application/zip"

        private const val KEY_UPDATER_PREF = "updater_card"
        private const val KEY_CHANGELOG = "changelog"
        private const val KEY_UPDATER_CATEGORY = "updater_cards"
        private const val KEY_LOCAL_UPDATE = "local_update"
        private const val KEY_MAINTAINER = "maintainer"
        private const val KEY_DONATE = "donate"
        private const val KEY_GROUP = "group"

        private val TIMESTAMP_REGEX = Regex("\\d{8}_\\d{6}")
        private val LOCAL_TIMESTAMP_FORMATTER =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").withZone(ZoneOffset.UTC)
    }
}
