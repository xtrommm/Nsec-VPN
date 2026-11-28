package com.nsec.vpn

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nsec.vpn.data.network.SpeedTestFeature
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TabSmokeTest {
    @Test
    fun testSpeedTestFeatureAvailability() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertFalse(SpeedTestFeature.isAvailable)
        SpeedTestFeature.showUnavailableToast(context)
    }
}
