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
package org.neoteric.ota.prefs

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Vibrator
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.PopupWindow
import android.widget.TextView
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import org.neoteric.ota.R
import org.neoteric.ota.UpdatesActivity
import org.neoteric.ota.controller.UpdaterController
import org.neoteric.ota.misc.Constants
import org.neoteric.ota.misc.StringGenerator
import org.neoteric.ota.misc.Utils
import org.neoteric.ota.model.Update
import org.neoteric.ota.model.UpdateStatus
import java.text.DateFormat
import java.text.NumberFormat
import kotlin.math.roundToInt

/**
 * A preference that displays the current OTA update card.
 */
class UpdaterCardPreference @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : Preference(context, attrs) {

    private val broadcastManager = LocalBroadcastManager.getInstance(context)
    private val vibrator: Vibrator? = context.getSystemService(Vibrator::class.java)
    private val updaterController = UpdaterController.getInstance(context)

    private var downloadId: String? = null

    private var actionButton: MaterialButton? = null
    private var optionsButton: ImageView? = null
    private var buildDate: TextView? = null
    private var buildName: TextView? = null
    private var buildSize: TextView? = null
    private var progressBar: LinearProgressIndicator? = null
    private var progressText: TextView? = null

    init {
        layoutResource = R.layout.pref_updater_card
    }

    fun setDownloadId(downloadId: String) {
        this.downloadId = downloadId
        notifyChanged()
    }

    fun notifyUpdateChanged() {
        notifyChanged()
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)

        actionButton = holder.findViewById(R.id.update_action) as? MaterialButton
        optionsButton = holder.findViewById(R.id.options_action) as? ImageView
        buildDate = holder.findViewById(R.id.build_date) as? TextView
        buildName = holder.findViewById(R.id.build_name) as? TextView
        buildSize = holder.findViewById(R.id.build_size) as? TextView
        progressBar = holder.findViewById(R.id.progress_bar) as? LinearProgressIndicator
        progressText = holder.findViewById(R.id.progress_text) as? TextView

        val actionBtn = actionButton ?: return
        val update = if (downloadId != null) updaterController.currentUpdate else null
        if (update == null) {
            actionBtn.isEnabled = false
            actionBtn.setText(R.string.action_download)
            actionBtn.icon = null
            optionsButton?.visibility = View.GONE
            return
        }

        holder.itemView.isSelected = true

        buildDate?.text = StringGenerator.getDateLocalizedUTC(
            context,
            DateFormat.LONG,
            update.timestamp,
        )
        buildName?.apply {
            text = update.name
            setCompoundDrawables(null, null, null, null)
        }

        val activeLayout = when (Utils.getPersistentStatus(context)) {
            UpdateStatus.Persistent.UNKNOWN -> update.status == UpdateStatus.STARTING
            UpdateStatus.Persistent.VERIFIED -> update.status == UpdateStatus.INSTALLING
            UpdateStatus.Persistent.DOWNLOADING,
            UpdateStatus.Persistent.STARTING_DOWNLOAD,
            -> true
            else -> throw IllegalStateException("Unknown persistent update status")
        }

        if (activeLayout) {
            handleActiveStatus(update, actionBtn)
        } else {
            handleNotActiveStatus(update, actionBtn)
        }
    }

    private fun handleActiveStatus(update: Update, actionBtn: MaterialButton) {
        var canDelete = false
        val downloadInfo = updaterController.downloadInfo
        val installInfo = updaterController.installInfo

        when {
            updaterController.isDownloading -> {
                val isStarting = update.status == UpdateStatus.STARTING
                canDelete = !isStarting
                val downloadedBytes = update.file?.length() ?: 0L
                val downloaded = Utils.readableFileSize(downloadedBytes)
                val total = Utils.readableFileSize(update.fileSize)
                val progressValue = downloadInfo.progress.coerceIn(0, 100)
                val percentage = NumberFormat.getPercentInstance().format(progressValue / 100.0)
                val eta = downloadInfo.eta
                progressText?.text = if (eta > 0L) {
                    val etaString = StringGenerator.formatETA(context, eta * 1_000L)
                    context.getString(
                        R.string.list_download_progress_eta_new,
                        downloaded,
                        total,
                        etaString,
                        percentage,
                    )
                } else {
                    context.getString(
                        R.string.list_download_progress_new,
                        downloaded,
                        total,
                        percentage,
                    )
                }
                setButtonAction(actionBtn, update, Action.PAUSE, enabled = !isStarting)
                updateProgressBar(indeterminate = isStarting, progress = progressValue)
            }
            updaterController.isInstallingUpdate -> {
                setButtonAction(
                    actionBtn,
                    update,
                    Action.INSTALL,
                    enabled = update.status == UpdateStatus.INSTALLATION_FAILED,
                )
                val notAB = !updaterController.isInstallingABUpdate
                val installProgress = installInfo.progress.coerceIn(0, 100)
                val statusLabel = context.getString(
                    when {
                        notAB -> R.string.dialog_prepare_zip_message
                        installInfo.finalizing -> R.string.finalizing_package
                        else -> R.string.installing_update
                    }
                )
                progressText?.text = if (installInfo.progress > 0) {
                    val percentage = NumberFormat.getPercentInstance().format(installProgress / 100.0)
                    "$statusLabel • $percentage"
                } else {
                    statusLabel
                }
                updateProgressBar(indeterminate = installInfo.progress <= 0, progress = installProgress)
            }
            updaterController.isVerifyingUpdate -> {
                setButtonAction(actionBtn, update, Action.INSTALL, enabled = false)
                progressText?.setText(R.string.list_verifying_update)
                updateProgressBar(indeterminate = true)
            }
            else -> {
                val isStarting = update.status == UpdateStatus.STARTING
                canDelete = !isStarting
                setButtonAction(actionBtn, update, Action.RESUME, enabled = !isBusy())
                val downloadedBytes = update.file?.length() ?: 0L
                val downloaded = Utils.readableFileSize(downloadedBytes)
                val total = Utils.readableFileSize(update.fileSize)
                val progressValue = downloadInfo.progress.coerceIn(0, 100)
                val percentage = NumberFormat.getPercentInstance().format(progressValue / 100.0)
                progressText?.text = context.getString(
                    R.string.list_download_progress_new,
                    downloaded,
                    total,
                    percentage,
                )
                updateProgressBar(indeterminate = false, progress = progressValue)
            }
        }

        buildName?.isSelected = false
        setupOptionMenuListeners(update, canDelete)
        progressBar?.visibility = View.VISIBLE
        progressText?.visibility = View.VISIBLE
        buildSize?.visibility = View.GONE
    }

    private fun updateProgressBar(indeterminate: Boolean, progress: Int = 0) {
        val bar = progressBar ?: return
        if (indeterminate) {
            bar.isIndeterminate = true
        } else {
            bar.setProgressCompat(progress, true)
        }
    }

    private fun handleNotActiveStatus(update: Update, actionBtn: MaterialButton) {
        when {
            Utils.getPersistentStatus(context) == UpdateStatus.Persistent.VERIFIED -> {
                setupOptionMenuListeners(update, canDelete = true)
                setButtonAction(
                    actionBtn,
                    update,
                    if (Utils.canInstall(update)) Action.INSTALL else Action.DELETE,
                    enabled = !isBusy(),
                )
            }
            !Utils.canInstall(update) -> {
                setupOptionMenuListeners(update, canDelete = false)
                actionBtn.isEnabled = false
            }
            else -> {
                setupOptionMenuListeners(update, canDelete = false)
                setButtonAction(actionBtn, update, Action.DOWNLOAD, enabled = !isBusy())
            }
        }

        buildSize?.text = Utils.readableFileSize(update.fileSize)
        progressBar?.visibility = View.GONE
        progressText?.visibility = View.GONE
        buildSize?.visibility = View.VISIBLE
        buildName?.isSelected = true
    }

    private fun setButtonAction(
        button: MaterialButton,
        update: Update,
        action: Action,
        enabled: Boolean,
    ) {
        val (textRes, iconRes, onClick) = when (action) {
            Action.DOWNLOAD -> Triple(
                R.string.action_download,
                R.drawable.ic_updateui_download,
                { startDownloadWithWarning() },
            )
            Action.PAUSE -> Triple(
                R.string.action_pause,
                R.drawable.ic_pause,
                {
                    updaterController.pauseDownload()
                    Unit
                },
            )
            Action.RESUME -> Triple(
                R.string.action_resume,
                R.drawable.ic_updateui_resume,
                {
                    val canResume = Utils.canInstall(update) ||
                        update.file?.length() == update.fileSize
                    if (canResume) {
                        updaterController.resumeDownload()
                    } else {
                        showSnackbar(context.getString(R.string.snack_update_not_installable))
                    }
                },
            )
            Action.INSTALL -> Triple(
                R.string.action_install,
                R.drawable.ic_updateui_install,
                {
                    if (Utils.canInstall(update)) {
                        buildInstallDialog(update).show()
                    } else {
                        showSnackbar(context.getString(R.string.snack_update_not_installable))
                    }
                },
            )
            Action.DELETE -> Triple(
                R.string.action_delete,
                R.drawable.ic_updateui_delete,
                { buildDeleteDialog().show() },
            )
        }

        button.setText(textRes)
        button.setIconResource(iconRes)
        button.isEnabled = enabled
        button.setOnClickListener {
            if (enabled) {
                Utils.doHapticFeedback(context, vibrator)
                onClick()
            }
        }
    }

    private fun startDownloadWithWarning() {
        broadcastManager.sendBroadcast(Intent(UpdatesActivity.ACTION_START_DOWNLOAD_WITH_WARNING))
    }

    private fun isBusy(): Boolean =
        updaterController.hasActiveDownloads ||
            updaterController.isVerifyingUpdate ||
            updaterController.isInstallingUpdate

    private fun buildDeleteDialog(): AlertDialog.Builder =
        AlertDialog.Builder(context)
            .setTitle(R.string.confirm_delete_dialog_title)
            .setMessage(R.string.confirm_delete_dialog_message)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                updaterController.removeUpdateAndNotify()
            }
            .setNegativeButton(android.R.string.cancel, null)

    private fun setupOptionMenuListeners(update: Update, canDelete: Boolean) {
        val anchor: View = optionsButton ?: buildDate ?: return
        val canExport = Utils.getPersistentStatus(context) == UpdateStatus.Persistent.VERIFIED &&
            !update.isLocal

        anchor.setOnClickListener {
            val menuView = LayoutInflater.from(context).inflate(R.layout.popup_menu, null)
            val popup = PopupWindow(
                menuView,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                true,
            ).apply {
                isOutsideTouchable = true
                elevation = 8f
            }

            menuView.findViewById<TextView>(R.id.menu_delete_action).apply {
                visibility = if (canDelete) View.VISIBLE else View.GONE
                setOnClickListener {
                    buildDeleteDialog().show()
                    popup.dismiss()
                }
            }
            menuView.findViewById<TextView>(R.id.menu_export_update).apply {
                visibility = if (canExport) View.VISIBLE else View.GONE
                setOnClickListener {
                    exportUpdate(update)
                    popup.dismiss()
                }
            }

            popup.showAsDropDown(anchor)
        }

        optionsButton?.visibility = if (canDelete || canExport) View.VISIBLE else View.GONE
    }

    private fun buildInstallDialog(update: Update): AlertDialog.Builder {
        if (!isBatteryLevelOk()) {
            val res = context.resources
            val message = res.getString(
                R.string.dialog_battery_low_message_pct,
                res.getInteger(R.integer.battery_ok_percentage_discharging),
                res.getInteger(R.integer.battery_ok_percentage_charging),
            )
            return AlertDialog.Builder(context)
                .setTitle(R.string.dialog_battery_low_title)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)
        }

        val (resId, extraMessage) = if (Utils.isABDevice) {
            R.string.apply_update_dialog_message_ab to ""
        } else {
            R.string.apply_update_dialog_message to " (${Constants.DOWNLOAD_PATH})"
        }

        return AlertDialog.Builder(context)
            .setTitle(R.string.apply_update_dialog_title)
            .setMessage(
                context.getString(resId, update.name, context.getString(android.R.string.ok)) +
                    extraMessage
            )
            .setPositiveButton(android.R.string.ok) { _, _ -> Utils.triggerUpdate(context) }
            .setNegativeButton(android.R.string.cancel, null)
    }

    private fun isBatteryLevelOk(): Boolean {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return true
        if (!intent.getBooleanExtra(BatteryManager.EXTRA_PRESENT, false)) {
            return true
        }
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 100)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val percent = ((100f * level) / scale).roundToInt()
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val required = if ((plugged and BATTERY_PLUGGED_ANY) != 0) {
            context.resources.getInteger(R.integer.battery_ok_percentage_charging)
        } else {
            context.resources.getInteger(R.integer.battery_ok_percentage_discharging)
        }
        return percent >= required
    }

    private fun exportUpdate(update: Update) {
        val intent = Intent(UpdatesActivity.ACTION_EXPORT_UPDATE).apply {
            putExtra(UpdatesActivity.EXTRA_UPDATE_NAME, update.name)
            putExtra(UpdatesActivity.EXTRA_UPDATE_FILE, update.file)
        }
        broadcastManager.sendBroadcast(intent)
    }

    private fun showSnackbar(text: String) {
        val intent = Intent(UpdatesActivity.ACTION_SHOW_SNACKBAR).apply {
            putExtra(UpdatesActivity.EXTRA_SNACKBAR_TEXT, text)
        }
        broadcastManager.sendBroadcast(intent)
    }

    override fun onDetached() {
        super.onDetached()
        actionButton = null
        optionsButton = null
        buildDate = null
        buildName = null
        buildSize = null
        progressBar = null
        progressText = null
    }

    private enum class Action {
        DOWNLOAD,
        PAUSE,
        RESUME,
        INSTALL,
        DELETE,
    }

    companion object {
        private const val BATTERY_PLUGGED_ANY =
            BatteryManager.BATTERY_PLUGGED_AC or
                BatteryManager.BATTERY_PLUGGED_USB or
                BatteryManager.BATTERY_PLUGGED_WIRELESS
    }
}
