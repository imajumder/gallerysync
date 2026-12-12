package com.galleriesync.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * What the upload half is doing right now, for the status screen: which file
 * and how far through the batch. In memory only - a killed run simply has no
 * progress to show.
 */
object SyncProgress {

    data class Run(val fileName: String = "", val done: Int = 0, val total: Int = 0)

    private val _running = MutableStateFlow<Run?>(null)
    val running: StateFlow<Run?> = _running

    fun begin(total: Int) {
        _running.value = Run(total = total)
    }

    fun next(fileName: String) {
        _running.value = _running.value?.let { it.copy(fileName = fileName, done = it.done + 1) }
    }

    fun end() {
        _running.value = null
    }
}
