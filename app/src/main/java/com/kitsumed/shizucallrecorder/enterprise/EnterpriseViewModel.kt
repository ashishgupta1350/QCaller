package com.kitsumed.shizucallrecorder.enterprise

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kitsumed.shizucallrecorder.R
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class LeadListState(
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
    val saved: Int? = null,
    /** Text in the paste-chat sheet; null while the sheet is closed. */
    val chatDraft: String? = null,
    val chatError: String? = null
)

/** The "Add WhatsApp lead" sheet. Kept here because a pasted chat can be too long for saved screen state. */
internal data class LeadForm(
    val phone: String = "",
    val name: String = "",
    val chat: String = "",
    val phoneError: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null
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
    internal val enabled: StateFlow<Boolean> = session.enabled
    internal val unpairedNotice: StateFlow<Boolean> = session.unpairedNotice

    private val todayState = MutableStateFlow(LeadListState())
    internal val today = todayState.asStateFlow()
    private val leadState = MutableStateFlow<LeadState?>(null)
    internal val lead = leadState.asStateFlow()
    private val leadFormState = MutableStateFlow<LeadForm?>(null)
    internal val leadForm = leadFormState.asStateFlow()
    private var chatWatch: Job? = null
    private val dialingLead = MutableStateFlow<String?>(null)
    internal val dialing = dialingLead.asStateFlow()
    /** Why the last call or WhatsApp from a list didn't open. */
    private val listErrorState = MutableStateFlow<String?>(null)
    internal val listError = listErrorState.asStateFlow()
    private val leadListRevision = MutableStateFlow(0)
    internal val leadsRevision = leadListRevision.asStateFlow()

    internal suspend fun allLeads(): List<CrmLead> {
        val api = EnterpriseApi.paired(app) ?: throw EnterpriseApi.Unpaired()
        return api.leads()
    }

    internal suspend fun dailyActivity(day: String): DailyActivity {
        val api = EnterpriseApi.paired(app) ?: throw EnterpriseApi.Unpaired()
        return api.dailyActivity(day)
    }

    fun refreshToday() {
        if (todayState.value.loading) return
        viewModelScope.launch {
            todayState.update { it.copy(loading = true, error = null) }
            todayState.value = try {
                val api = EnterpriseApi.paired(app) ?: throw EnterpriseApi.Unpaired()
                LeadListState(api.today(), loaded = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                todayState.value.copy(loading = false, loaded = true, error = enterpriseErrorText(app, error))
            }
        }
    }

    /** Shows [text] on the open lead, or above the list when no lead is open. */
    private fun contactFailed(leadId: String, text: String) {
        if (leadState.value?.id == leadId) leadState.update { it?.copy(error = text) } else listErrorState.value = text
    }

    /** Asks the CRM for the number and hands it straight to the dialer. The number is never stored. */
    internal fun dial(leadId: String, name: String, masked: String?, onNumber: (String) -> Unit) {
        if (dialingLead.value != null || !EnterpriseRules.isServerId(leadId)) return
        dialingLead.value = leadId
        listErrorState.value = null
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
                contactFailed(leadId, enterpriseErrorText(app, error))
            } finally {
                dialingLead.value = null
            }
        }
    }

    /** Like [dial], for opening the lead's WhatsApp chat. */
    internal fun whatsApp(leadId: String, onNumber: (String) -> Unit) {
        if (dialingLead.value != null || !EnterpriseRules.isServerId(leadId)) return
        dialingLead.value = leadId
        listErrorState.value = null
        viewModelScope.launch {
            try {
                val api = EnterpriseApi.paired(app) ?: throw EnterpriseApi.Unpaired()
                onNumber(api.dial(leadId, whatsApp = true))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                contactFailed(leadId, enterpriseErrorText(app, error))
            } finally {
                dialingLead.value = null
            }
        }
    }

    /** Sets when to call a lead back, straight from the list. Null clears it. The reason stays as it was. */
    internal fun scheduleFollowUp(leadId: String, at: Long?) {
        listErrorState.value = null
        viewModelScope.launch {
            try {
                (EnterpriseApi.paired(app) ?: throw EnterpriseApi.Unpaired()).followUp(leadId, at, null)
                Enterprise.followUpChanged(app, leadId)
                leadListRevision.update { it + 1 }
                refreshToday()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                contactFailed(leadId, enterpriseErrorText(app, error))
            }
        }
    }

    internal fun whatsAppMissing(leadId: String) = contactFailed(leadId, app.getString(R.string.enterprise_whatsapp_not_installed))

    internal fun openLead(id: String) = openLead(LeadState(id))

    private fun openLead(state: LeadState) {
        if (!EnterpriseRules.isServerId(state.id)) return
        leadState.value = state
        loadLead(state.id)
    }

    // ---- WhatsApp leads ----

    internal fun startLeadForm() {
        leadFormState.value = LeadForm()
    }

    internal fun editLeadForm(change: (LeadForm) -> LeadForm) = leadFormState.update { it?.let(change) }

    internal fun closeLeadForm() {
        leadFormState.value = null
    }

    /** Adds the lead (or finds the one that already has this number), then its chat, and opens it. */
    internal fun saveWhatsAppLead() {
        val form = leadFormState.value ?: return
        if (form.busy) return
        val phone = EnterpriseRules.normalizePhone(form.phone)
        if (phone == null) {
            leadFormState.value = form.copy(phoneError = true)
            return
        }
        leadFormState.value = form.copy(busy = true, error = null)
        viewModelScope.launch {
            try {
                val api = EnterpriseApi.paired(app) ?: throw EnterpriseApi.Unpaired()
                var saved = R.string.enterprise_whatsapp_lead_added
                val id = try {
                    api.addLead(form.name.trim().ifEmpty { app.getString(R.string.enterprise_whatsapp_unnamed, phone.takeLast(4)) }, phone, "WhatsApp ad").lead.id
                } catch (error: EnterpriseApi.HttpError) {
                    if (error.status != 409) throw error
                    saved = R.string.enterprise_whatsapp_lead_exists
                    api.lookup(phone).leadId ?: throw error
                }
                // The lead is saved now. If only the chat fails, it opens with the pasted text kept for another try.
                val chatError = if (form.chat.isBlank()) null else try {
                    api.saveChat(id, form.chat)
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    enterpriseErrorText(app, error)
                }
                leadFormState.value = null
                openLead(LeadState(id, saved = saved, chatDraft = form.chat.takeIf { chatError != null }, chatError = chatError))
                leadListRevision.update { it + 1 }
                refreshToday()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                leadFormState.update { it?.copy(busy = false, error = enterpriseErrorText(app, error)) }
            }
        }
    }

    internal fun editChat(text: String?) = leadState.update { it?.copy(chatDraft = text, chatError = null) }

    internal fun saveChat() {
        val current = leadState.value ?: return
        val text = current.chatDraft
        if (current.busy || text == null) return
        if (text.isBlank()) {
            leadState.value = current.copy(chatError = app.getString(R.string.enterprise_whatsapp_paste_first))
            return
        }
        leadState.value = current.copy(busy = true, error = null, chatError = null, saved = null)
        viewModelScope.launch {
            try {
                val api = EnterpriseApi.paired(app) ?: throw EnterpriseApi.Unpaired()
                val added = api.saveChat(current.id, text)
                leadState.update {
                    if (it?.id == current.id) it.copy(busy = false, chatDraft = null,
                        saved = if (added > 0) R.string.enterprise_whatsapp_saved else R.string.enterprise_whatsapp_nothing_new) else it
                }
                loadLead(current.id)
                leadListRevision.update { it + 1 }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                leadState.update { if (it?.id == current.id) it.copy(busy = false, chatError = enterpriseErrorText(app, error)) else it }
            }
        }
    }

    /** Refreshes the open lead until the AI has read its chat, for at most three minutes. */
    private fun watchChat(id: String) {
        chatWatch?.cancel()
        chatWatch = viewModelScope.launch {
            repeat(30) {
                delay(6_000)
                val shown = leadState.value?.takeIf { it.id == id } ?: return@launch
                if (shown.busy) return@repeat
                val detail = try {
                    EnterpriseApi.paired(app)?.lead(id) ?: return@launch
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return@repeat
                }
                leadState.update { if (it?.id == id && !it.busy) it.copy(detail = detail) else it }
                if (detail.chat?.status != "queued") {
                    // The AI may have set a follow-up from the chat.
                    if (detail.lead.nextCallAt != shown.detail?.lead?.nextCallAt) Enterprise.followUpChanged(app, id)
                    leadListRevision.update { it + 1 }
                    refreshToday()
                    return@launch
                }
            }
        }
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
                if (detail.chat?.status == "queued") watchChat(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                leadState.update { if (it?.id == id) it.copy(loading = false, error = enterpriseErrorText(app, error)) else it }
            }
        }
    }

    /** Hides the open lead from the lists and closes it. */
    internal fun archiveLead() {
        val current = leadState.value ?: return
        if (current.busy) return
        leadState.value = current.copy(busy = true, error = null, saved = null)
        viewModelScope.launch {
            try {
                val api = EnterpriseApi.paired(app) ?: throw EnterpriseApi.Unpaired()
                api.archive(current.id, true)
                leadState.update { if (it?.id == current.id) null else it }
                todayState.update { today -> today.copy(items = today.items.filter { it.id != current.id }) }
                Enterprise.followUpChanged(app, current.id)
                leadListRevision.update { it + 1 }
                refreshToday()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                leadState.update { if (it?.id == current.id) it.copy(busy = false, error = enterpriseErrorText(app, error)) else it }
            }
        }
    }

    internal fun restoreLead() = change(R.string.enterprise_restored) { api, id -> api.archive(id, false) }

    internal fun setStage(stage: String, lostReason: String?) = change(R.string.enterprise_saved_stage) { api, id ->
        api.stage(id, stage, lostReason)
    }

    internal fun beginLeadEdit() {
        leadState.update { it?.copy(error = null, saved = null) }
    }

    internal fun setFollowUp(at: Long?, reason: String?) = change(R.string.enterprise_saved_follow_up) { api, id ->
        api.followUp(id, at, reason)
    }

    internal fun updateNeeds(budget: String?, configuration: String?, purpose: String?) = change(R.string.enterprise_saved_needs) { api, id ->
        api.updateNeeds(id, budget, configuration, purpose)
    }

    internal fun addNote(text: String) = change(R.string.enterprise_saved_note) { api, id ->
        api.note(id, text.trim().take(4000))
        null
    }

    private fun change(saved: Int, action: suspend (EnterpriseApi, String) -> CrmLead?) {
        val current = leadState.value ?: return
        if (current.busy) return
        leadState.value = current.copy(busy = true, error = null, saved = null)
        viewModelScope.launch {
            try {
                val api = EnterpriseApi.paired(app) ?: throw EnterpriseApi.Unpaired()
                val updated = action(api, current.id)
                if (saved == R.string.enterprise_saved_follow_up || saved == R.string.enterprise_saved_stage) {
                    Enterprise.followUpChanged(app, current.id)
                }
                val detail = try {
                    api.lead(current.id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    current.detail?.let { if (updated != null) it.copy(lead = updated) else it }
                }
                leadState.update {
                    if (it?.id == current.id) it.copy(detail = detail ?: it.detail, busy = false, saved = saved) else it
                }
                leadListRevision.update { it + 1 }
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
