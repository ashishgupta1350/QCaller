package com.kitsumed.shizucallrecorder.enterprise

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kitsumed.shizucallrecorder.R
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class TodayState(
    val items: List<CrmLead> = emptyList(),
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val error: String? = null
)

internal data class LeadState(
    val id: String,
    val detail: LeadDetail? = null,
    val loading: Boolean = true,
    val busy: Boolean = false,
    val error: String? = null,
    val saved: Int? = null
)

internal fun enterpriseErrorText(context: Context, error: Throwable): String = when (error) {
    is EnterpriseApi.Unpaired -> context.getString(R.string.enterprise_unpaired)
    is EnterpriseApi.Failure -> error.message ?: context.getString(R.string.enterprise_error_generic)
    is IOException -> context.getString(R.string.enterprise_error_network)
    else -> context.getString(R.string.enterprise_error_generic)
}

class EnterpriseViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val session = EnterpriseSession.get(application)
    internal val account: StateFlow<EnterpriseAccount?> = session.account
    internal val unpairedNotice: StateFlow<Boolean> = session.unpairedNotice

    private val todayState = MutableStateFlow(TodayState())
    internal val today = todayState.asStateFlow()
    private val leadState = MutableStateFlow<LeadState?>(null)
    internal val lead = leadState.asStateFlow()
    private val dialingLead = MutableStateFlow<String?>(null)
    internal val dialing = dialingLead.asStateFlow()

    fun refreshToday() {
        if (todayState.value.loading) return
        viewModelScope.launch {
            todayState.update { it.copy(loading = true, error = null) }
            todayState.value = try {
                val api = EnterpriseApi.paired(app) ?: throw EnterpriseApi.Unpaired()
                TodayState(api.today(), loaded = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                todayState.value.copy(loading = false, loaded = true, error = enterpriseErrorText(app, error))
            }
        }
    }

    /** Asks the CRM for the number and hands it straight to the dialer. The number is never stored or shown. */
    internal fun dial(leadId: String, name: String, masked: String?, onNumber: (String) -> Unit) {
        if (dialingLead.value != null || !EnterpriseRules.isServerId(leadId)) return
        dialingLead.value = leadId
        viewModelScope.launch {
            try {
                val api = EnterpriseApi.paired(app) ?: throw EnterpriseApi.Unpaired()
                val phone = api.dial(leadId)
                withContext(Dispatchers.IO) {
                    EnterpriseRules.normalizePhone(phone)?.let { Enterprise.rememberDial(app, leadId, name, masked, it) }
                }
                onNumber(phone)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val text = enterpriseErrorText(app, error)
                if (leadState.value?.id == leadId) leadState.update { it?.copy(error = text) }
                else todayState.update { it.copy(error = text) }
            } finally {
                dialingLead.value = null
            }
        }
    }

    internal fun openLead(id: String) {
        if (!EnterpriseRules.isServerId(id)) return
        leadState.value = LeadState(id)
        loadLead(id)
    }

    internal fun closeLead() {
        leadState.value = null
    }

    private fun loadLead(id: String) {
        viewModelScope.launch {
            try {
                val api = EnterpriseApi.paired(app) ?: throw EnterpriseApi.Unpaired()
                val detail = api.lead(id)
                leadState.update { if (it?.id == id) it.copy(detail = detail, loading = false, error = null) else it }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                leadState.update { if (it?.id == id) it.copy(loading = false, error = enterpriseErrorText(app, error)) else it }
            }
        }
    }

    internal fun setStage(stage: String, lostReason: String?) = change(R.string.enterprise_saved_stage) { api, id ->
        api.stage(id, stage, lostReason)
    }

    internal fun setFollowUp(at: Long?) = change(R.string.enterprise_saved_follow_up) { api, id -> api.followUp(id, at) }

    internal fun addNote(text: String) = change(R.string.enterprise_saved_note) { api, id -> api.note(id, text.trim().take(4000)) }

    private fun change(saved: Int, action: suspend (EnterpriseApi, String) -> Unit) {
        val current = leadState.value ?: return
        if (current.busy) return
        leadState.value = current.copy(busy = true, error = null, saved = null)
        viewModelScope.launch {
            try {
                val api = EnterpriseApi.paired(app) ?: throw EnterpriseApi.Unpaired()
                action(api, current.id)
                val detail = runCatching { api.lead(current.id) }.getOrNull()
                leadState.update {
                    if (it?.id == current.id) it.copy(detail = detail ?: it.detail, busy = false, saved = saved) else it
                }
                refreshToday()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                leadState.update { if (it?.id == current.id) it.copy(busy = false, error = enterpriseErrorText(app, error)) else it }
            }
        }
    }

    internal fun dismissUnpairedNotice() = session.dismissUnpairedNotice()
}
