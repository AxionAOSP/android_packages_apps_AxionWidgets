/*
 * Copyright (C) 2025-2026 AxionOS Project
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

package com.android.axion.widgets.cardlab.tile

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.os.PowerManager
import android.os.Vibrator
import com.android.axion.platform.AxFeatureState
import com.android.axion.platform.AxPlatformFeature
import com.android.axion.widgets.AxionApp
import com.android.axion.widgets.AxionProvider
import com.android.axion.widgets.data.*
import com.android.axion.widgets.platform.AxPlatformBridge
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

@Singleton
class TileRepository
@Inject
constructor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val bridge: AxPlatformBridge,
) : AxionProvider<TilesData> {

    companion object {
        private const val SYSUI_PKG = "com.android.systemui"

        fun specToFeature(spec: String): String? =
            if (AxPlatformFeature.isCustomFeature(spec)) spec else AxPlatformFeature.resolve(spec)

        fun resolveRemoteIcon(spec: String, state: AxFeatureState?): Icon? {
            if (state == null || TileIcons.hasIcon(spec)) return null
            state.icon?.let { return it }
            val sysUiRes = state.iconRes
            if (sysUiRes != 0) {
                return Icon.createWithResource(SYSUI_PKG, sysUiRes)
            }
            return null
        }

        fun isStateAvailable(state: AxFeatureState?): Boolean {
            if (state == null || state.isEmpty) return true
            return state.isAvailable && state.tileState != AxFeatureState.TILE_STATE_UNAVAILABLE
        }

        fun get(context: Context): TileRepository {
            val app = context.applicationContext as AxionApp
            return app.appComponent.tileRepository()
        }
    }

    private val _tileStates = MutableStateFlow<Map<String, TileStateInfo>>(emptyMap())
    private val _widgetVersion = MutableStateFlow(0)
    private val featureJobs = ConcurrentHashMap<String, Job>()
    private var activeCustomSpecs: Set<String> = emptySet()
    private var screenReceiverRegistered = false

    private val screenReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_ON -> updateCustomListening(true)
                    Intent.ACTION_SCREEN_OFF -> updateCustomListening(false)
                }
            }
        }

    data class TileStateInfo(
        val isActive: Boolean = false,
        val isAvailable: Boolean = true,
        val label: String? = null,
        val secondaryLabel: String? = null,
        val ringerMode: Int? = null,
        val hasVibrator: Boolean = true,
        val remoteIcon: Icon? = null,
    )

    override val dataFlow: Flow<TilesData?> =
        combine(_tileStates, _widgetVersion) { states, _ -> buildActiveTiles(states) }

    init {
        refreshActiveWidgets()
    }

    @Synchronized
    fun shutdown() {
        bridge.cancelPendingRetries()
        featureJobs.values.forEach { it.cancel() }
        featureJobs.clear()
        _tileStates.value = emptyMap()
        if (activeCustomSpecs.isNotEmpty()) {
            activeCustomSpecs = emptySet()
            bridge.setTilesListening(emptyArray(), false)
        }
        if (screenReceiverRegistered) {
            runCatching { context.unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
        }
    }

    @Synchronized
    fun refreshActiveWidgets() {
        val widgetIds = WidgetPrefs.getAllWidgetIds(context)
        val activeSpecs = widgetIds.mapNotNull { WidgetPrefs.getWidgetAction(context, it) }.toSet()
        val activeFeatures = activeSpecs.mapNotNull { specToFeature(it) }.toSet()

        val staleFeatures = featureJobs.keys.filter { it !in activeFeatures }
        if (staleFeatures.isNotEmpty()) {
            staleFeatures.forEach { feature -> featureJobs.remove(feature)?.cancel() }
            _tileStates.update { current -> current - staleFeatures.toSet() }
        }

        activeSpecs.forEach { spec -> observeSpec(spec) }
        val customSpecs = activeSpecs.filter { AxPlatformFeature.isCustomFeature(it) }.toSet()
        syncCustomSpecsLifecycle(customSpecs)
        _widgetVersion.value = _widgetVersion.value + 1
    }

    @Synchronized
    private fun syncCustomSpecsLifecycle(customSpecs: Set<String>) {
        val previous = activeCustomSpecs
        activeCustomSpecs = customSpecs
        if (customSpecs.isEmpty()) {
            if (previous.isNotEmpty()) {
                bridge.setTilesListening(emptyArray(), false)
            }
            if (screenReceiverRegistered) {
                runCatching { context.unregisterReceiver(screenReceiver) }
                screenReceiverRegistered = false
            }
            return
        }
        if (!screenReceiverRegistered) {
            val filter =
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }
            context.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            screenReceiverRegistered = true
        }
        val interactive =
            context.getSystemService(PowerManager::class.java)?.isInteractive != false
        if (interactive && customSpecs != previous) {
            bridge.setTilesListening(customSpecs.toTypedArray(), true)
        } else if (!interactive && previous.isNotEmpty()) {
            bridge.setTilesListening(emptyArray(), false)
        }
    }

    @Synchronized
    private fun updateCustomListening(interactive: Boolean) {
        val specs = activeCustomSpecs
        if (specs.isEmpty()) return
        if (interactive) {
            bridge.setTilesListening(specs.toTypedArray(), true)
        } else {
            bridge.setTilesListening(emptyArray(), false)
        }
    }

    private fun observeSpec(spec: String) {
        val feature = specToFeature(spec) ?: return
        featureJobs.computeIfAbsent(feature) {
            scope.launch {
                bridge.stateFlow(feature).collect { state ->
                    if (state.isEmpty) return@collect
                    val info = parseFeatureState(feature, state)
                    _tileStates.update { current -> current + (feature to info) }
                }
            }
        }
    }

    private fun parseFeatureState(feature: String, state: AxFeatureState): TileStateInfo {
        val isRingerSpec = feature == AxPlatformFeature.RINGER_MODE
        val available = isStateAvailable(state)
        return TileStateInfo(
            isActive = available && state.isActive,
            isAvailable = available,
            label = state.label,
            secondaryLabel = state.secondaryLabel,
            ringerMode =
                if (isRingerSpec) {
                    state.takeIf { it.hasRingerMode() }?.getRingerMode(0)
                } else {
                    null
                },
            hasVibrator =
                if (isRingerSpec) {
                    state.hasVibrator() && hasVibrator()
                } else {
                    true
                },
            remoteIcon = resolveRemoteIcon(feature, state),
        )
    }

    fun startObservingSpec(spec: String) {
        observeSpec(spec)
        refreshActiveWidgets()
    }

    private fun buildActiveTiles(states: Map<String, TileStateInfo>): TilesData {
        val widgetIds = WidgetPrefs.getAllWidgetIds(context)
        return widgetIds
            .mapNotNull { widgetId ->
                val spec = WidgetPrefs.getWidgetAction(context, widgetId) ?: return@mapNotNull null
                val feature = specToFeature(spec)
                val info = feature?.let { states[it] }
                val isAvailable = info?.isAvailable ?: true
                val isActive = isAvailable && info?.isActive == true
                val ringerMode = info?.ringerMode
                val hasVibrator =
                    if (TileIcons.isRingerSpec(spec)) {
                        (info?.hasVibrator ?: true) && hasVibrator()
                    } else {
                        true
                    }
                val label = buildTileLabel(spec, info?.label, info?.secondaryLabel, ringerMode)
                widgetId to
                    TileData(
                        spec = spec,
                        isActive = isActive,
                        iconRes = TileIcons.getIcon(spec, isActive, ringerMode),
                        widgetId = widgetId,
                        label = label,
                        secondaryLabel = info?.secondaryLabel,
                        ringerMode = ringerMode,
                        hasVibrator = hasVibrator,
                        isAvailable = isAvailable,
                        remoteIcon = info?.remoteIcon,
                    )
            }
            .toMap()
    }

    fun toggle(spec: String) {
        val feature = specToFeature(spec) ?: return
        bridge.toggle(feature)
    }

    fun setValue(spec: String, value: Int) {
        val feature = specToFeature(spec) ?: return
        bridge.setValue(feature, value)
    }

    private fun hasVibrator(): Boolean =
        context.getSystemService(Vibrator::class.java)?.hasVibrator() == true

    data class AvailableTile(val spec: String, val label: String, val category: String? = null)

    fun onConfigureOpened() {
        bridge.discoverCustomTiles()
    }

    fun queryAvailableTiles(): Flow<List<AvailableTile>> =
        combine(bridge.connectionFlow, bridge.catalogVersion) { connected, _ -> connected }
            .map {
                bridge.connect()
                val features = bridge.getSupportedFeatures()
                if (features.isEmpty()) {
                    emptyList()
                } else {
                    val allStates = bridge.getAllStates()
                    features
                        .map { feature ->
                            val state = allStates[feature] ?: bridge.getState(feature)
                            val fallbackLabel =
                                AxPlatformFeature.parseCustomComponent(feature)
                                    ?.className
                                    ?.substringAfterLast('.')
                                    ?.removeSuffix("TileService")
                                    ?.removeSuffix("Service")
                                    ?.ifEmpty { feature }
                                    ?: feature.replaceFirstChar { ch -> ch.uppercase() }
                            AvailableTile(
                                spec = feature,
                                label = state.label?.takeIf { s -> s.isNotEmpty() } ?: fallbackLabel,
                                category = state.category ?: AxPlatformFeature.getCategory(feature),
                            )
                        }
                        .sortedWith(
                            compareBy<AvailableTile> {
                                if (AxPlatformFeature.isCustomFeature(it.spec)) 1 else 0
                            }.thenBy { it.label.lowercase() }
                        )
                }
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)
}

internal fun buildTileLabel(
    spec: String,
    label: String?,
    secondaryLabel: String?,
    ringerMode: Int?,
): String {
    val fallback =
        AxPlatformFeature.parseCustomComponent(spec)
            ?.className
            ?.substringAfterLast('.')
            ?.removeSuffix("TileService")
            ?.removeSuffix("Service")
            ?.ifEmpty { spec }
            ?: spec.replaceFirstChar { it.uppercase() }
    val baseLabel = label?.takeIf { it.isNotEmpty() } ?: fallback
    return if (ringerMode != null) {
        secondaryLabel?.takeIf { it.isNotEmpty() } ?: baseLabel
    } else {
        baseLabel
    }
}
