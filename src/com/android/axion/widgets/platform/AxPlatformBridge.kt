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

package com.android.axion.widgets.platform

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.android.axion.platform.AxFeatureState
import com.android.axion.platform.AxPlatformClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onStart

@Singleton
class AxPlatformBridge @Inject constructor(context: Context) {

    companion object {
        private const val TAG = "AxPlatformBridge"
    }

    private val client = AxPlatformClient.getInstance().also { it.init(context) }
    private val handler = Handler(Looper.getMainLooper())
    private val callbackExecutor = Executor { command -> handler.post(command) }
    private val ioExecutor =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "ax-widgets-platform").apply { isDaemon = true }
        }
    private val stateFlows = ConcurrentHashMap<String, MutableSharedFlow<AxFeatureState>>()
    private val knownKeys = ConcurrentHashMap.newKeySet<String>()
    private val _connectionFlow = MutableStateFlow(client.isAvailable)
    val connectionFlow: StateFlow<Boolean> = _connectionFlow.asStateFlow()
    private val _catalogVersion = MutableStateFlow(0)
    val catalogVersion: StateFlow<Int> = _catalogVersion.asStateFlow()

    @Volatile private var registered = false

    private val retryToken = Any()

    private val callback =
        AxPlatformClient.StateCallback { key, state ->
            if (!_connectionFlow.value) {
                _connectionFlow.value = true
            }
            if (key == AxPlatformClient.KEY_SUPPORTED_FEATURES || knownKeys.add(key)) {
                _catalogVersion.value = _catalogVersion.value + 1
            }
            stateFlows[key]?.tryEmit(state)
        }

    private fun awaitInitialConnection(attempt: Int = 0) {
        handler.removeCallbacksAndMessages(retryToken)
        if (client.isAvailable) {
            if (!_connectionFlow.value) {
                _connectionFlow.value = true
            }
            syncAllStatesAsync()
            return
        }
        if (attempt < 20) {
            handler.postDelayed({ awaitInitialConnection(attempt + 1) }, retryToken, 150L)
        }
    }

    fun cancelPendingRetries() {
        handler.removeCallbacksAndMessages(retryToken)
    }

    private fun syncAllStatesAsync() {
        ioExecutor.execute {
            if (!client.isAvailable) return@execute
            val allStates = client.states
            for ((k, v) in allStates) {
                knownKeys.add(k)
                stateFlows[k]?.tryEmit(v)
            }
            _catalogVersion.value = _catalogVersion.value + 1
        }
    }

    @Synchronized
    fun connect() {
        if (registered) {
            if (client.isAvailable && !_connectionFlow.value) {
                _connectionFlow.value = true
                syncAllStatesAsync()
            }
            return
        }
        registered = true
        client.registerCallback(callbackExecutor, callback)
        awaitInitialConnection()
        Log.d(TAG, "Connected to AxPlatform service")
    }

    fun stateFlow(key: String): Flow<AxFeatureState> {
        connect()
        return getOrCreateFlow(key).onStart {
            val cached = client.getState(key)
            if (!cached.isEmpty) emit(cached)
        }
    }

    fun getState(key: String): AxFeatureState = client.getState(key)

    fun getAllStates(): Map<String, AxFeatureState> = client.states

    fun toggle(feature: String) = client.toggle(feature)

    fun setValue(feature: String, value: Int) = client.setValue(feature, value)

    fun getSupportedFeatures(): Array<String> = client.supportedFeatures

    fun discoverCustomTiles() {
        connect()
        ioExecutor.execute { client.discoverCustomTiles() }
    }

    fun setTilesListening(specs: Array<String>, listening: Boolean) {
        val csv = if (listening && specs.isNotEmpty()) specs.joinToString(",") else ""
        ioExecutor.execute { client.setCustomTilesListening(csv) }
    }

    private fun getOrCreateFlow(key: String): MutableSharedFlow<AxFeatureState> {
        return stateFlows.computeIfAbsent(key) {
            MutableSharedFlow(
                replay = 1,
                extraBufferCapacity = 1,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )
        }
    }
}
