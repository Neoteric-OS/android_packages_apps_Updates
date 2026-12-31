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

import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.CheckBox
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import androidx.preference.PreferenceManager
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.airbnb.lottie.LottieAnimationView
import com.airbnb.lottie.LottieProperty
import com.airbnb.lottie.model.KeyPath
import com.airbnb.lottie.value.LottieValueCallback
import com.android.settingslib.collapsingtoolbar.CollapsingToolbarBaseActivity
import com.google.android.material.snackbar.Snackbar
import org.json.JSONException
import org.neoteric.ota.controller.ABUpdateInstaller
import org.neoteric.ota.controller.UpdaterController
import org.neoteric.ota.controller.UpdaterService
import org.neoteric.ota.download.DownloadClient
import org.neoteric.ota.misc.Constants
import org.neoteric.ota.misc.Utils
import org.neoteric.ota.model.Update
import org.neoteric.ota.model.UpdateStatus
import java.io.File
import java.io.IOException
import java.util.UUID

class UpdatesActivity : CollapsingToolbarBaseActivity(), UpdatesFragment.UpdateListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val stopRefreshRunnable = Runnable {
        swipeRefresh?.isRefreshing = false
        handleRefreshButtonState()
    }

    private var updaterService: UpdaterService? = null
    private var isServiceBound = false
    private var isReceiverRegistered = false

    private var updatesFragment: UpdatesFragment? = null
    private var swipeRefresh: SwipeRefreshLayout? = null
    private var restartDialog: AlertDialog? = null
    private var updateStatus: UpdateStatus = UpdateStatus.UNKNOWN
    private var refreshButtonEnabled = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, service: IBinder) {
            updaterService = (service as UpdaterService.LocalBinder).service
            getUpdatesList()
        }

        override fun onServiceDisconnected(componentName: ComponentName) {
            updaterService = null
            updatesFragment?.refreshUpdaterPref()
        }
    }

    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UpdaterController.ACTION_UPDATE_STATUS -> {
                    val status = intent.getSerializableExtra(
                        UpdaterController.EXTRA_STATUS,
                        UpdateStatus::class.java,
                    ) ?: return
                    handleStatusChange(status)
                    updatesFragment?.refreshUpdaterPref()
                }
                UpdaterController.ACTION_NETWORK_UNAVAILABLE -> {
                    showSnackbar(R.string.snack_download_failed, Snackbar.LENGTH_LONG)
                }
                UpdaterController.ACTION_DOWNLOAD_PROGRESS,
                UpdaterController.ACTION_INSTALL_PROGRESS,
                -> updatesFragment?.refreshUpdaterPref()
                UpdaterController.ACTION_UPDATE_REMOVED -> {
                    hideUpdates()
                    downloadUpdatesList(manualRefresh = false)
                }
                ExportUpdateService.ACTION_EXPORT_STATUS -> {
                    val status = intent.getIntExtra(ExportUpdateService.EXTRA_EXPORT_STATUS, -1)
                    handleExportStatusChanged(status)
                }
                ABUpdateInstaller.ACTION_RESTART_PENDING -> {
                    hideUpdates()
                    showRestartPendingDialog()
                }
                ACTION_START_DOWNLOAD_WITH_WARNING -> startDownloadWithWarning()
                ACTION_SHOW_SNACKBAR -> {
                    intent.getStringExtra(EXTRA_SNACKBAR_TEXT)?.let {
                        showSnackbar(it, Snackbar.LENGTH_LONG)
                    }
                }
                ACTION_EXPORT_UPDATE -> {
                    val name = intent.getStringExtra(EXTRA_UPDATE_NAME)
                    val file = intent.getSerializableExtra(EXTRA_UPDATE_FILE, File::class.java)
                    if (name != null && file != null) {
                        exportUpdate(name, file)
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_updates)

        if (ABUpdateInstaller.needsReboot()) {
            return
        }

        updatesFragment = (supportFragmentManager.findFragmentById(R.id.updater_view) as? UpdatesFragment)
            ?: UpdatesFragment().also {
                supportFragmentManager.beginTransaction()
                    .replace(R.id.updater_view, it)
                    .commit()
            }

        updateLottieColor(findViewById(R.id.no_new_updates_animation))
        setupRefreshComponents()
        refreshAnimationStart()
    }

    override fun onStart() {
        super.onStart()
        try {
            val intent = Intent(this, UpdaterService::class.java)
            startService(intent)
            if (ABUpdateInstaller.needsReboot()) {
                showRestartPendingDialog()
                return
            }
            isServiceBound = bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        } catch (_: IllegalStateException) {
        }

        val filter = IntentFilter().apply {
            addAction(UpdaterController.ACTION_UPDATE_STATUS)
            addAction(UpdaterController.ACTION_DOWNLOAD_PROGRESS)
            addAction(UpdaterController.ACTION_INSTALL_PROGRESS)
            addAction(UpdaterController.ACTION_UPDATE_REMOVED)
            addAction(UpdaterController.ACTION_NETWORK_UNAVAILABLE)
            addAction(ExportUpdateService.ACTION_EXPORT_STATUS)
            addAction(ABUpdateInstaller.ACTION_RESTART_PENDING)
            addAction(ACTION_START_DOWNLOAD_WITH_WARNING)
            addAction(ACTION_SHOW_SNACKBAR)
            addAction(ACTION_EXPORT_UPDATE)
        }
        LocalBroadcastManager.getInstance(this).registerReceiver(broadcastReceiver, filter)
        isReceiverRegistered = true
    }

    override fun onStop() {
        if (isReceiverRegistered) {
            LocalBroadcastManager.getInstance(this).unregisterReceiver(broadcastReceiver)
            isReceiverRegistered = false
        }
        if (isServiceBound) {
            unbindService(serviceConnection)
            isServiceBound = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(stopRefreshRunnable)
        restartDialog?.apply {
            setOnDismissListener(null)
            dismiss()
        }
        restartDialog = null
        super.onDestroy()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_toolbar, menu)
        menu.findItem(R.id.menu_refresh)?.apply {
            icon?.mutate()?.alpha = if (refreshButtonEnabled) 255 else 130
            isEnabled = refreshButtonEnabled
        }
        return super.onCreateOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.menu_refresh) {
            downloadUpdatesList(manualRefresh = true)
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    override fun addedUpdate() {
        showUpdates(showChangelog = false)
        Utils.triggerUpdate(this)
    }

    override fun importDisabled() {
        showSnackbar(R.string.local_update_import_disabled, Snackbar.LENGTH_LONG)
    }

    override fun importFailed() {
        showSnackbar(R.string.local_update_import_failure, Snackbar.LENGTH_LONG)
    }

    private fun updateRefreshButtonState(enabled: Boolean) {
        refreshButtonEnabled = enabled
        invalidateOptionsMenu()
    }

    private fun showRestartPendingDialog() {
        if (isFinishing || isDestroyed || restartDialog?.isShowing == true) return
        restartDialog = AlertDialog.Builder(this)
            .setTitle(R.string.reboot_needed_dialog_title)
            .setMessage(R.string.reboot_needed_dialog_summary)
            .setPositiveButton(R.string.reboot) { _, _ -> Utils.rebootDevice(this) }
            .setNegativeButton(android.R.string.cancel, null)
            .setCancelable(false)
            .setOnDismissListener {
                restartDialog = null
                finish()
            }
            .show()
    }

    private fun handleExportStatusChanged(status: Int) {
        val messageRes = when (status) {
            ExportUpdateService.EXPORT_STATUS_RUNNING -> R.string.dialog_export_title
            ExportUpdateService.EXPORT_STATUS_ALREADY_RUNNING -> R.string.toast_already_exporting
            ExportUpdateService.EXPORT_STATUS_SUCCESS -> R.string.notification_export_success
            ExportUpdateService.EXPORT_STATUS_FAILED -> R.string.notification_export_fail
            else -> return
        }
        showSnackbar(messageRes, Snackbar.LENGTH_SHORT)
    }

    private fun setupRefreshComponents() {
        swipeRefresh = findViewById<SwipeRefreshLayout>(R.id.swiperefresh).apply {
            isEnabled = false
            setColorSchemeColors(getColor(R.color.settingslib_materialColorPrimary))
            setProgressBackgroundColorSchemeColor(
                getColor(R.color.settingslib_materialColorSurfaceContainerHigh)
            )
        }
        updateRefreshButtonState(false)
    }

    private fun hideUpdates() {
        findViewById<View>(R.id.no_new_updates_view)?.visibility = View.VISIBLE
        updatesFragment?.hideUpdaterPref()
        updatesFragment?.showChangelog(false)
    }

    private fun resolveThemeColor(attrRes: Int, fallbackColorRes: Int): Int {
        val typedValue = TypedValue()
        if (!theme.resolveAttribute(attrRes, typedValue, true)) {
            return ContextCompat.getColor(this, fallbackColorRes)
        }
        return if (typedValue.resourceId != 0) {
            ContextCompat.getColor(this, typedValue.resourceId)
        } else {
            typedValue.data
        }
    }

    private fun updateLottieColor(animationView: LottieAnimationView?) {
        animationView ?: return
        val iconColor = resolveThemeColor(
            android.R.attr.colorControlNormal,
            R.color.settingslib_materialColorOnSurfaceVariant,
        )
        animationView.addValueCallback(
            KeyPath("**"),
            LottieProperty.COLOR,
            LottieValueCallback(iconColor),
        )

        val tickColor = resolveThemeColor(
            android.R.attr.textColorPrimaryInverse,
            R.color.settingslib_materialColorSurfaceContainer,
        )
        animationView.addValueCallback(
            KeyPath("tick Outlines", "**"),
            LottieProperty.STROKE_COLOR,
            LottieValueCallback(tickColor),
        )
    }

    private fun isUpdateDisplayable(update: Update?): Boolean =
        update != null &&
            update.status != UpdateStatus.INSTALLATION_FAILED &&
            update.status != UpdateStatus.DELETED &&
            (update.isLocal || Utils.isCompatible(update))

    private fun showUpdates(showChangelog: Boolean) {
        if (ABUpdateInstaller.needsReboot()) return

        val currentUpdate = updaterService?.updaterController?.currentUpdate
        if (!isUpdateDisplayable(currentUpdate)) {
            hideUpdates()
            return
        }

        updateStatus = currentUpdate!!.status
        handleRefreshButtonState()
        findViewById<View>(R.id.no_new_updates_view)?.visibility = View.GONE
        updatesFragment?.apply {
            setDownloadId(currentUpdate.downloadId)
            showUpdaterPref()
            showChangelog(showChangelog && !currentUpdate.isLocal)
        }
    }

    @Throws(IOException::class, JSONException::class)
    private fun loadUpdatesList(jsonFile: File, manualRefresh: Boolean) {
        Log.d(TAG, "Adding remote updates")
        val controller = updaterService?.updaterController ?: return

        val currentUpdate = controller.currentUpdate
        if (currentUpdate != null && currentUpdate.isLocal) {
            if (currentUpdate.status != UpdateStatus.INSTALLATION_FAILED) {
                showUpdates(showChangelog = false)
                return
            }
            controller.removeUpdate(cleanupLocalOnly = false)
        }

        val newUpdate = Utils.parseJson(jsonFile, compatibleOnly = true)
        val hasActiveRemote = controller.isDownloading ||
            controller.isVerifyingUpdate ||
            controller.isInstallingUpdate
        val updateAvailable = newUpdate != null || hasActiveRemote
        if (newUpdate != null) {
            controller.addUpdate(newUpdate)
        } else if (!hasActiveRemote) {
            val existing = controller.currentUpdate
            if (existing != null && !existing.isLocal) {
                controller.removeUpdate(cleanupLocalOnly = false)
            }
        }

        if (manualRefresh) {
            showSnackbar(
                if (updateAvailable) R.string.update_found_notification else R.string.snack_no_updates_found,
                Snackbar.LENGTH_SHORT,
            )
        }

        if (updateAvailable) {
            showUpdates(showChangelog = true)
        } else {
            hideUpdates()
        }
    }

    private fun getUpdatesList() {
        val controller = updaterService?.updaterController
        val currentUpdate = controller?.currentUpdate
        if (currentUpdate != null && currentUpdate.isLocal) {
            if (currentUpdate.status != UpdateStatus.INSTALLATION_FAILED) {
                showUpdates(showChangelog = false)
                refreshAnimationStop()
                return
            }
            controller.removeUpdate(cleanupLocalOnly = false)
        }

        val jsonFile = Utils.getCachedUpdateList(this)
        if (jsonFile.exists()) {
            try {
                loadUpdatesList(jsonFile, manualRefresh = false)
                Log.d(TAG, "Cached list parsed")
            } catch (e: Exception) {
                when (e) {
                    is IOException, is JSONException -> {
                        Log.e(TAG, "Error while parsing json list", e)
                        hideUpdates()
                    }
                    else -> throw e
                }
            }
            refreshAnimationStop()
        } else {
            downloadUpdatesList(manualRefresh = false)
        }
    }

    private fun processNewJson(json: File, jsonNew: File, manualRefresh: Boolean) {
        try {
            loadUpdatesList(jsonNew, manualRefresh)
            if (json.exists() && Utils.checkForNewUpdates(json, jsonNew, fromBoot = false)) {
                UpdatesCheckReceiver.updateRepeatingUpdatesCheck(this)
            }
            UpdatesCheckReceiver.cancelUpdatesCheck(this)
            jsonNew.renameTo(json)
        } catch (e: Exception) {
            when (e) {
                is IOException, is JSONException -> {
                    Log.e(TAG, "Could not read json", e)
                    jsonNew.delete()
                    showSnackbar(R.string.snack_updates_check_failed, Snackbar.LENGTH_LONG)
                    hideUpdates()
                }
                else -> throw e
            }
        }
    }

    private fun downloadUpdatesList(manualRefresh: Boolean) {
        val jsonFile = Utils.getCachedUpdateList(this)
        val jsonFileTmp = File("${jsonFile.absolutePath}${UUID.randomUUID()}")
        val url = Utils.jsonURL
        Log.d(TAG, "Checking $url")

        val callback = object : DownloadClient.DownloadCallback {
            override fun onFailure(cancelled: Boolean) {
                Log.e(TAG, "Could not download updates list")
                jsonFileTmp.delete()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (!cancelled) {
                        showSnackbar(R.string.snack_updates_check_failed, Snackbar.LENGTH_LONG)
                    }
                    val currentUpdate = updaterService?.updaterController?.currentUpdate
                    if (isUpdateDisplayable(currentUpdate)) {
                        showUpdates(showChangelog = !currentUpdate!!.isLocal)
                    } else {
                        hideUpdates()
                    }
                    refreshAnimationStop()
                }
            }

            override fun onSuccess() {
                runOnUiThread {
                    if (isFinishing || isDestroyed) {
                        jsonFileTmp.delete()
                        return@runOnUiThread
                    }
                    Log.d(TAG, "List downloaded")
                    processNewJson(jsonFile, jsonFileTmp, manualRefresh)
                    refreshAnimationStop()
                }
            }
        }

        val downloadClient = try {
            DownloadClient.create(
                url = url,
                destination = jsonFileTmp,
                callback = callback,
            )
        } catch (e: IOException) {
            Log.e(TAG, "Could not build download client", e)
            showSnackbar(R.string.snack_updates_check_failed, Snackbar.LENGTH_LONG)
            hideUpdates()
            refreshAnimationStop()
            return
        }

        refreshAnimationStart()
        downloadClient.start()
    }

    private fun refreshAnimationStart() {
        if (swipeRefresh == null) {
            setupRefreshComponents()
        }
        mainHandler.removeCallbacks(stopRefreshRunnable)
        updateRefreshButtonState(false)
        swipeRefresh?.isRefreshing = true
    }

    private fun refreshAnimationStop() {
        if (swipeRefresh == null) {
            setupRefreshComponents()
        }
        mainHandler.removeCallbacks(stopRefreshRunnable)
        mainHandler.postDelayed(stopRefreshRunnable, REFRESH_STOP_DELAY_MS)
    }

    private fun handleStatusChange(status: UpdateStatus) {
        val controller = updaterService?.updaterController
        val currentUpdate = controller?.currentUpdate
        if (currentUpdate != null && currentUpdate.isLocal && status == UpdateStatus.INSTALLATION_FAILED) {
            updateStatus = status
            showSnackbar(R.string.installing_update_error, Snackbar.LENGTH_LONG)
            controller.removeUpdate(cleanupLocalOnly = false)
            hideUpdates()
            handleRefreshButtonState()
            return
        }
        if (updateStatus == status) return

        updateStatus = status
        handleRefreshButtonState()

        val messageRes = when (status) {
            UpdateStatus.DOWNLOAD_ERROR -> R.string.snack_download_failed
            UpdateStatus.VERIFICATION_FAILED -> R.string.snack_download_verification_failed
            UpdateStatus.VERIFIED -> R.string.snack_download_verified
            UpdateStatus.INSTALLATION_FAILED -> R.string.installing_update_error
            else -> return
        }
        showSnackbar(messageRes, Snackbar.LENGTH_LONG)
    }

    private fun handleRefreshButtonState() {
        val enabled = when (updateStatus) {
            UpdateStatus.UNKNOWN,
            UpdateStatus.DOWNLOAD_ERROR,
            UpdateStatus.DELETED,
            UpdateStatus.VERIFICATION_FAILED,
            UpdateStatus.INSTALLATION_FAILED,
            -> true
            else -> false
        }
        Log.d(TAG, "handleRefreshButtonState, status is: $updateStatus, enabled=$enabled")
        updateRefreshButtonState(enabled)
    }

    private fun showSnackbar(stringId: Int, duration: Int) {
        showSnackbar(getString(stringId), duration)
    }

    private fun showSnackbar(text: String, duration: Int) {
        val anchor = findViewById<View>(R.id.view_snackbar) ?: return
        val themedContext = ContextThemeWrapper(
            this,
            com.google.android.material.R.style.Theme_Material3_DynamicColors_DayNight,
        )
        Snackbar.make(themedContext, anchor, text, duration).show()
    }

    private fun startDownloadWithWarning() {
        val controller = updaterService?.updaterController ?: return
        if (!Utils.isNetworkAvailable(this)) {
            controller.notifyNetworkUnavailable()
            return
        }
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val warn = prefs.getBoolean(Constants.PREF_METERED_NETWORK_WARNING, true)
        if (!Utils.isNetworkMetered(this) || !warn) {
            controller.startDownload()
            return
        }

        val checkboxView = LayoutInflater.from(this).inflate(R.layout.checkbox_view, null)
        val checkbox = checkboxView.findViewById<CheckBox>(R.id.checkbox).apply {
            setText(R.string.checkbox_metered_network_warning)
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.update_over_metered_network_title)
            .setMessage(R.string.update_over_metered_network_message)
            .setView(checkboxView)
            .setPositiveButton(R.string.action_download) { _, _ ->
                if (checkbox.isChecked) {
                    prefs.edit { putBoolean(Constants.PREF_METERED_NETWORK_WARNING, false) }
                }
                controller.startDownload()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun exportUpdate(updateName: String, updateFile: File) {
        val dest = try {
            File(Utils.exportPath, updateName)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Failed to prepare export path", e)
            showSnackbar(R.string.notification_export_fail, Snackbar.LENGTH_SHORT)
            return
        }
        val intent = Intent(this, ExportUpdateService::class.java).apply {
            action = ExportUpdateService.ACTION_START_EXPORTING
            putExtra(ExportUpdateService.EXTRA_SOURCE_FILE, updateFile)
            putExtra(ExportUpdateService.EXTRA_DEST_FILE, dest)
        }
        startService(intent)
    }

    companion object {
        private const val TAG = "UpdatesActivity"
        private const val REFRESH_STOP_DELAY_MS = 1_000L

        const val ACTION_START_DOWNLOAD_WITH_WARNING = "action_start_download_with_warning"
        const val ACTION_SHOW_SNACKBAR = "action_show_snackbar"
        const val EXTRA_SNACKBAR_TEXT = "extra_snackbar_text"
        const val ACTION_EXPORT_UPDATE = "action_export_update"
        const val EXTRA_UPDATE_NAME = "extra_update_name"
        const val EXTRA_UPDATE_FILE = "extra_update_file"
    }
}
