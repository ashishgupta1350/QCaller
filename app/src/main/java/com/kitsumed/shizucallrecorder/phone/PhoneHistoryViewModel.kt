package com.kitsumed.shizucallrecorder.phone

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class SmsInbox(val messages: List<SmsMessage>, val hasOlder: Boolean)

class PhoneHistoryViewModel(application: Application) : AndroidViewModel(application) {
    private val recentCalls = MutableStateFlow<Result<List<RecentCall>>?>(null)
    internal val recents = recentCalls.asStateFlow()
    private val smsInbox = MutableStateFlow<Result<SmsInbox>?>(null)
    internal val inbox = smsInbox.asStateFlow()

    private var recentsObserver: Job? = null
    private val recentsRefresh = MutableStateFlow(0)
    private var smsObserver: Job? = null
    private val smsLimit = MutableStateFlow(100)

    internal fun observeRecents(allowed: Boolean) {
        if (!allowed) {
            recentsObserver?.cancel()
            recentCalls.value = null
        } else if (recentsObserver?.isActive != true) {
            val app = getApplication<Application>()
            recentsObserver = viewModelScope.launch {
                combine(callLogChanges(app), recentsRefresh) { _, _ -> Unit }.collectLatest {
                    // Several provider notifications can describe a single call-log update.
                    if (recentCalls.value != null) delay(120)
                    val loaded = withContext(Dispatchers.IO) { runCatching { loadRecentCalls(app) } }
                    if (loaded.isSuccess || recentCalls.value?.isSuccess != true) recentCalls.value = loaded
                }
            }
        }
    }

    internal fun refreshRecents() {
        recentsRefresh.update { it + 1 }
    }

    internal fun observeSms(allowed: Boolean, limit: Int) {
        if (!allowed) {
            smsObserver?.cancel()
            smsInbox.value = null
            return
        }
        smsLimit.value = limit
        if (smsObserver?.isActive == true) return

        val app = getApplication<Application>()
        smsObserver = viewModelScope.launch {
            var revision = 0
            var loadedRevision = -1
            val changes = smsChanges(app).map { ++revision }
            combine(changes, smsLimit) { version, requested -> version to requested }.collectLatest { (version, requested) ->
                val current = smsInbox.value?.getOrNull()
                if (loadedRevision == version && current != null &&
                    (current.messages.size == requested || !current.hasOlder && current.messages.size < requested)) {
                    return@collectLatest
                }
                val before = if (loadedRevision == version && current != null &&
                    current.hasOlder && requested > current.messages.size) current.messages.lastOrNull() else null
                val loaded = withContext(Dispatchers.IO) {
                    runCatching {
                        val cached = if (before == null) emptyList() else checkNotNull(current).messages
                        val pageSize = requested - cached.size
                        val page = loadSms(app, pageSize + 1, before)
                        SmsInbox(cached + page.take(pageSize), page.size > pageSize)
                    }
                }
                if (loaded.isSuccess) {
                    loadedRevision = version
                    smsInbox.value = loaded
                } else if (current == null) {
                    smsInbox.value = loaded
                }
            }
        }
    }
}
