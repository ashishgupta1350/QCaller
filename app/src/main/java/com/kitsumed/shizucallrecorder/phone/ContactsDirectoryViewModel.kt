package com.kitsumed.shizucallrecorder.phone

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ContactsDirectory(
    val contacts: List<ContactNumber>,
    val mostCalled: Result<List<FrequentContact>>?
)

class ContactsDirectoryViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application.applicationContext
    private val current = MutableStateFlow<Result<ContactsDirectory>?>(null)
    internal val directory = current.asStateFlow()
    private val refreshRequests = MutableStateFlow(0)
    private var permissions: Pair<Boolean, Boolean>? = null
    private var observer: Job? = null
    private var lastRefresh: Long? = null

    internal fun observe(canReadContacts: Boolean, canReadCallLog: Boolean) {
        val access = canReadContacts to canReadCallLog
        if (permissions == access) {
            refreshIfStale()
            return
        }
        permissions = access
        observer?.cancel()
        lastRefresh = null
        if (!canReadContacts) {
            current.value = null
            return
        }
        if (!canReadCallLog) current.update { it?.map { directory -> directory.copy(mostCalled = null) } }

        observer = viewModelScope.launch {
            var contactRevision = 0
            val contactEvents = contactChanges(app).map { ++contactRevision }
            val callEvents = if (canReadCallLog) callLogChanges(app) else flowOf(Unit)
            var loadedVersion: Pair<Int, Int>? = null
            var rows = emptyList<ContactNumber>()
            var numberIndex: FrequentContactIndex? = null
            combine(contactEvents, callEvents, refreshRequests) { revision, _, request -> revision to request }
                .collectLatest { version ->
                    if (version != loadedVersion) {
                        val contacts = withContext(Dispatchers.IO) { runCatching { loadContacts(app, "") } }
                        contacts.onFailure { error ->
                            if (current.value?.isSuccess != true) current.value = Result.failure(error)
                            return@collectLatest
                        }
                        val updatedRows = contacts.getOrThrow()
                        if (updatedRows != rows) {
                            rows = updatedRows
                            numberIndex = null
                        }
                        loadedVersion = version
                    }
                    val ranked = if (canReadCallLog) {
                        val index = numberIndex?.let { Result.success(it) } ?: withContext(Dispatchers.Default) {
                            runCatching { FrequentContactIndex(app, rows) }
                        }.also { numberIndex = it.getOrNull() }
                        withContext(Dispatchers.IO) { index.mapCatching { it.mostCalled(app) } }
                    } else null
                    val previous = current.value?.getOrNull()
                    val top = if (ranked?.isFailure == true && previous?.contacts == rows) {
                        previous.mostCalled ?: ranked
                    } else ranked
                    // Publish contacts and the matching ranking together so the list never jumps on entry.
                    current.value = Result.success(ContactsDirectory(rows, top))
                    lastRefresh = SystemClock.elapsedRealtime()
                }
        }
    }

    internal fun refresh() {
        refreshRequests.update { it + 1 }
    }

    internal fun refreshIfStale() {
        val last = lastRefresh ?: return
        if (SystemClock.elapsedRealtime() - last >= TimeUnit.DAYS.toMillis(1)) refresh()
    }
}
