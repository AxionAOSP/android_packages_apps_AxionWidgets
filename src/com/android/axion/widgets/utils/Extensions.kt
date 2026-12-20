/*
 * Copyright (C) 2025 AxionOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the
 * License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the specific language governing
 * permissions and limitations under the License.
 */

package com.android.axion.widgets.utils

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.os.SystemProperties
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import com.android.axion.widgets.data.*
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*

fun RemoteViews.setTextOrHide(viewId: Int, text: String?) {
    if (text.isNullOrEmpty()) {
        setViewVisibility(viewId, View.GONE)
    } else {
        setViewVisibility(viewId, View.VISIBLE)
        setTextViewText(viewId, text)
    }
}

fun RemoteViews.setIconOrHide(viewId: Int, bitmap: Bitmap?) {
    if (bitmap != null) {
        setViewVisibility(viewId, View.VISIBLE)
        setImageViewBitmap(viewId, bitmap)
    } else {
        setViewVisibility(viewId, View.GONE)
    }
}

fun Context.clockPendingIntent(requestCode: Int = 0, fallback: Intent? = null): PendingIntent? {
    val alarmsIntent =
        Intent(AlarmClock.ACTION_SHOW_ALARMS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val target =
        when {
            packageManager.resolveActivity(alarmsIntent, 0) != null -> alarmsIntent
            else ->
                packageManager.getLaunchIntentForPackage("com.android.deskclock")
                    ?: packageManager.getLaunchIntentForPackage("com.google.android.deskclock")
                    ?: fallback
        } ?: return null
    target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return PendingIntent.getActivity(
        this,
        requestCode,
        target,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

fun Context.calendarPendingIntent(requestCode: Int = 0): PendingIntent? {
    val timeUri =
        ContentUris.withAppendedId(
            CalendarContract.CONTENT_URI.buildUpon().appendPath("time").build(),
            System.currentTimeMillis(),
        )
    val viewIntent = Intent(Intent.ACTION_VIEW, timeUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val categoryIntent =
        Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_APP_CALENDAR)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val target =
        when {
            packageManager.resolveActivity(viewIntent, 0) != null -> viewIntent
            packageManager.resolveActivity(categoryIntent, 0) != null -> categoryIntent
            else -> null
        } ?: return null
    return PendingIntent.getActivity(
        this,
        requestCode,
        target,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

fun Context.widgetConfigPendingIntent(widgetId: Int, activityClass: Class<*>): PendingIntent {
    val intent =
        Intent(this, activityClass).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
    return PendingIntent.getActivity(
        this,
        widgetId,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

inline fun <reified T> T.logger(msg: String) {
    val DEBUG = SystemProperties.getBoolean("persist.sys.axion_widgets_debug", false)
    if (DEBUG) Log.d(T::class.java.simpleName + ": AxLogger", msg)
}

val callbackFlowCache = mutableMapOf<Any, Flow<*>>()
val broadcastFlowCache = mutableMapOf<String, Flow<*>>()

inline fun <reified T, Callback> callbackFlow(
    initial: T? = null,
    scope: CoroutineScope,
    crossinline register: (Callback) -> Unit,
    crossinline unregister: (Callback) -> Unit,
    crossinline createCallback: (emit: (T?) -> Unit) -> Callback,
    crossinline onCallbackCreated: (Callback) -> Unit = {},
): Flow<T?> {
    val key = T::class

    @Suppress("UNCHECKED_CAST")
    return callbackFlowCache.getOrPut(key) {
        val flow =
            kotlinx.coroutines.flow.callbackFlow<T?> {
                val callback: Callback = createCallback { value -> trySend(value).isSuccess }
                register(callback)
                onCallbackCreated(callback)

                Tracker.get()
                    .addCloseable(
                        object : SafeCloseable {
                            override fun close() {
                                try {
                                    unregister(callback)
                                } catch (_: Exception) {}
                            }
                        }
                    )

                awaitClose {
                    try {
                        unregister(callback)
                    } catch (_: Exception) {}
                }
            }

        flow.distinctUntilChanged().shareIn(scope, SharingStarted.Lazily, replay = 1)
    } as Flow<T?>
}

fun <T> Context.broadcastFlow(
    filter: IntentFilter,
    scope: CoroutineScope,
    parseIntent: (Intent) -> T,
): Flow<T> {
    val key = filter.toString()

    @Suppress("UNCHECKED_CAST")
    return broadcastFlowCache.getOrPut(key) {
        val flow =
            kotlinx.coroutines.flow.callbackFlow<T> {
                val receiver =
                    object : BroadcastReceiver() {
                        override fun onReceive(context: Context?, intent: Intent?) {
                            intent?.let { trySend(parseIntent(it)).isSuccess }
                        }
                    }

                val stickyIntent = registerReceiver(receiver, filter)
                stickyIntent?.let { trySend(parseIntent(it)).isSuccess }

                Tracker.get()
                    .addCloseable(
                        object : SafeCloseable {
                            override fun close() {
                                try {
                                    unregisterReceiver(receiver)
                                } catch (_: Exception) {}
                            }
                        }
                    )

                awaitClose {
                    try {
                        unregisterReceiver(receiver)
                    } catch (_: Exception) {}
                }
            }

        flow.distinctUntilChanged().shareIn(scope, SharingStarted.Lazily, replay = 1)
    } as Flow<T>
}

class Updatable<T>(private val onChanged: (T?) -> Unit) : ReadWriteProperty<Any?, T?> {

    constructor(onChanged: () -> Unit) : this({ _ -> onChanged() })

    private var backing: T? = null

    override fun getValue(thisRef: Any?, property: KProperty<*>): T? = backing

    override fun setValue(thisRef: Any?, property: KProperty<*>, value: T?) {
        if (value != backing) {
            backing = value
            onChanged(value)
        }
    }
}
