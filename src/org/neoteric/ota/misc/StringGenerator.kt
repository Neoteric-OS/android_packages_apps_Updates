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

import android.content.Context
import org.neoteric.ota.R
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object StringGenerator {

    private const val SECOND_IN_MILLIS = 1_000L
    private const val MINUTE_IN_MILLIS = SECOND_IN_MILLIS * 60
    private const val HOUR_IN_MILLIS = MINUTE_IN_MILLIS * 60

    fun getDateLocalizedUTC(context: Context, dateFormat: Int, unixTimestamp: Long): String {
        val formatter = DateFormat.getDateInstance(dateFormat, getCurrentLocale(context)).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return formatter.format(Date(unixTimestamp * 1_000L))
    }

    fun getChangelogDate(unixTimestamp: Long): String {
        val formatter = SimpleDateFormat("yyyy_MM_dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return formatter.format(Date(unixTimestamp * 1_000L))
    }

    fun formatETA(context: Context, millis: Long): String {
        val res = context.resources
        return when {
            millis >= HOUR_IN_MILLIS -> {
                val hours = ((millis + 1_800_000L) / HOUR_IN_MILLIS).toInt()
                res.getQuantityString(R.plurals.eta_hours, hours, hours)
            }
            millis >= MINUTE_IN_MILLIS -> {
                val minutes = ((millis + 30_000L) / MINUTE_IN_MILLIS).toInt()
                res.getQuantityString(R.plurals.eta_minutes, minutes, minutes)
            }
            else -> {
                val seconds = ((millis + 500L) / SECOND_IN_MILLIS).toInt()
                res.getQuantityString(R.plurals.eta_seconds, seconds, seconds)
            }
        }
    }

    private fun getCurrentLocale(context: Context): Locale =
        context.resources.configuration.locales
            .getFirstMatch(context.resources.assets.locales)
            ?: Locale.getDefault()
}
