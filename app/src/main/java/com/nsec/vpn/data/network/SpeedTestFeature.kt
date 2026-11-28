package com.nsec.vpn.data.network

import android.content.Context
import android.widget.Toast
import com.nsec.vpn.R

/**
 * Feature stub for VPN Speed Test.
 *
 * Plug in the new server-based implementation here when ready.
 */
object SpeedTestFeature {
    const val isAvailable: Boolean = false

    fun showUnavailableToast(context: Context) {
        Toast.makeText(
            context.applicationContext,
            context.getString(R.string.speed_test_unavailable),
            Toast.LENGTH_SHORT
        ).show()
    }
}
