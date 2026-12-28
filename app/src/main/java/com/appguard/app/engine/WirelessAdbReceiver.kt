package com.appguard.app.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput

/** 接收无线调试引导通知的点击与配对码输入。 */
class WirelessAdbReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            WirelessAdbService.ACTION_START_SEARCH -> WirelessAdbService.start(context)
            WirelessAdbService.ACTION_CANCEL_PAIR -> context.startForegroundService(
                WirelessAdbService.cancelPairIntent(context)
            )
            WirelessAdbService.ACTION_PAIR -> {
                val code = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(WirelessAdbReceiver.EXTRA_REMOTE_INPUT_KEY)
                    ?.toString()
                    ?.trim()
                    .orEmpty()
                val port = intent.getIntExtra(WirelessAdbService.EXTRA_PAIRING_PORT, -1)
                if (port > 0 && code.length == 6 && code.all { it.isDigit() }) {
                    WirelessAdbService.submitPairingCode(context, port, code)
                } else {
                    WirelessAdbService.start(context)
                }
            }
        }
    }

    companion object {
        const val EXTRA_REMOTE_INPUT_KEY = "appguard_pairing_code"
    }
}
