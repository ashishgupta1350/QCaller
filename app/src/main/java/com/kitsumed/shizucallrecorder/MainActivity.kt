/*
 * ShizuCallRecorder: FOSS Call recording powered through ADB/Shizuku!
 *  Copyright (C) 2026-present kitsumed (Med)
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.kitsumed.shizucallrecorder

import android.content.Intent
import com.kitsumed.shizucallrecorder.updates.ACTION_OPEN_UPDATES
import com.kitsumed.shizucallrecorder.updates.AppUpdates
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.kitsumed.shizucallrecorder.enterprise.Enterprise
import com.kitsumed.shizucallrecorder.enterprise.EnterpriseRules
import com.kitsumed.shizucallrecorder.enterprise.EnterpriseSession
import com.kitsumed.shizucallrecorder.phone.CallEndedNotice
import com.kitsumed.shizucallrecorder.transcription.ACTION_OPEN_TRANSCRIPT
import com.kitsumed.shizucallrecorder.transcription.EXTRA_TRANSCRIPT_ID
import com.kitsumed.shizucallrecorder.transcription.TranscriptStore
import kotlinx.coroutines.flow.update

internal sealed interface AppRoute {
    data class Dial(val number: String) : AppRoute
    data class Transcript(val id: String) : AppRoute
    data object Updates : AppRoute
    /** QCaller Enterprise: a CRM notification opens the lead. */
    data class CrmLead(val id: String) : AppRoute
    /** QCaller Enterprise: a scanned `qcaller-enterprise://pair` link fills in Settings › Company. */
    data class PairCompany(val link: String) : AppRoute
}

class MainActivity : AppCompatActivity() {
    private var route by mutableStateOf<AppRoute?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!EnterpriseSession.get(this).enabled.value && savedInstanceState == null) Enterprise.cancelBackgroundWork(this)
        if (savedInstanceState?.getBoolean("route_handled") != true) readRoute(intent)
        enableEdgeToEdge()
        setContent { AppNavigationScreen(route, onRouteHandled = { route = null }) }
    }

    override fun onResume() {
        super.onResume()
        AppUpdates.schedule(this)
        Enterprise.appOpened(this)
    }

    override fun onStart() {
        super.onStart()
        CallEndedNotice.setMainVisible(this, true)
    }

    override fun onStop() {
        CallEndedNotice.setMainVisible(this, false)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readRoute(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("route_handled", route == null)
        super.onSaveInstanceState(outState)
    }

    private fun readRoute(intent: Intent) {
        if (!EnterpriseSession.get(this).enabled.value && (intent.data?.scheme == Enterprise.PAIR_SCHEME ||
                intent.action == Enterprise.ACTION_OPEN_LEAD)) return
        if (intent.action == Intent.ACTION_VIEW && intent.data?.scheme == Enterprise.PAIR_SCHEME) {
            route = intent.dataString?.takeIf { EnterpriseRules.parsePairLink(it) != null }?.let(AppRoute::PairCompany)
            return
        }
        route = when (intent.action) {
            Intent.ACTION_DIAL, Intent.ACTION_VIEW -> {
                val number = intent.data?.takeIf { it.scheme == "tel" }?.schemeSpecificPart
                if (number != null || (intent.action == Intent.ACTION_DIAL && intent.data == null))
                    AppRoute.Dial(number.orEmpty()) else null
            }
            ACTION_OPEN_UPDATES -> AppRoute.Updates
            ACTION_OPEN_TRANSCRIPT -> intent.getStringExtra(EXTRA_TRANSCRIPT_ID)
                ?.takeIf(TranscriptStore::isId)?.let(AppRoute::Transcript)
            Enterprise.ACTION_AFTER_CALL -> {
                Enterprise.sheetRequests.update { it + 1 }
                null
            }
            Enterprise.ACTION_OPEN_LEAD -> intent.getStringExtra(Enterprise.EXTRA_LEAD_ID)
                ?.takeIf(EnterpriseRules::isServerId)?.let(AppRoute::CrmLead)
            else -> null
        }
    }
}
