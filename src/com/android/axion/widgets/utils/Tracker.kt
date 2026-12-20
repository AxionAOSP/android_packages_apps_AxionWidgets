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

import kotlinx.coroutines.CoroutineScope

class Tracker private constructor() : SafeCloseable {

    private val lock = Any()
    private val closeables = mutableListOf<SafeCloseable>()
    private var closed = false

    var scope: CoroutineScope? = null

    companion object {
        @Volatile private var INSTANCE: Tracker? = null

        fun get(): Tracker {
            return INSTANCE ?: synchronized(this) { INSTANCE ?: Tracker().also { INSTANCE = it } }
        }

        fun destroy() {
            val inst = synchronized(this) { INSTANCE.also { INSTANCE = null } }
            inst?.close()
        }
    }

    fun addCloseable(closeable: SafeCloseable) {
        val closeNow =
            synchronized(lock) {
                if (closed) {
                    true
                } else {
                    closeables.add(closeable)
                    false
                }
            }
        if (closeNow) {
            runCatching { closeable.close() }
        }
    }

    fun removeCloseable(closeable: SafeCloseable) {
        val removed = synchronized(lock) { closeables.remove(closeable) }
        if (removed) {
            runCatching { closeable.close() }
        }
    }

    override fun close() {
        val snapshot: List<SafeCloseable>
        synchronized(lock) {
            closed = true
            snapshot = closeables.asReversed().toList()
            closeables.clear()
        }
        for (item in snapshot) {
            runCatching { item.close() }
                .onFailure {
                    logger(
                        "Failed to close -> ${item::class.simpleName}@${item.hashCode()} : ${it.message}"
                    )
                }
        }
    }
}
