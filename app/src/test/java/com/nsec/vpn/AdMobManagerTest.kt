package com.nsec.vpn

import androidx.test.core.app.ApplicationProvider
import com.nsec.vpn.data.monetization.AdMobConfig
import com.nsec.vpn.data.monetization.AdMobManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AdMobManagerTest {

    @Test
    fun adsStayDisabledUntilSdkInitializationAndRemoteKillSwitchClearsThem() {
        var ready: (() -> Unit)? = null
        var initializationCount = 0
        val manager = AdMobManager(ApplicationProvider.getApplicationContext(), initializeSdk = { initializationCount++; ready = it })
        manager.updateConfig(AdMobConfig(nativeEnabled = true, rewardedEnabled = true, interstitialEnabled = true))
        assertFalse(manager.config.value.nativeEnabled)
        assertFalse(manager.config.value.rewardedEnabled)
        assertFalse(manager.canShowInterstitial())
        manager.initialize()
        manager.initialize()
        assertEquals(1, initializationCount)
        assertFalse(manager.config.value.nativeEnabled)
        ready!!.invoke()
        assertTrue(manager.config.value.nativeEnabled)
        manager.updateConfig(AdMobConfig(nativeEnabled = false, rewardedEnabled = false, interstitialEnabled = false))
        assertFalse(manager.config.value.nativeEnabled)
        assertFalse(manager.config.value.rewardedEnabled)
        assertFalse(manager.canShowInterstitial())
    }

    @Test
    fun canShowInterstitial_respectsFrequencyCapping() {
        val manager = AdMobManager(ApplicationProvider.getApplicationContext(), initializeSdk = { it() })
        manager.initialize()
        manager.updateConfig(
            AdMobConfig(
                interstitialEnabled = true,
                interstitialIntervalSeconds = 60
            )
        )

        // Initially can show interstitial
        assertTrue(manager.canShowInterstitial())

        // After presenting, frequency capping prevents immediate re-showing
        manager.recordInterstitialShown()
        assertFalse(manager.canShowInterstitial())
    }

    @Test
    fun canShowInterstitial_whenDisabled_returnsFalse() {
        val manager = AdMobManager(ApplicationProvider.getApplicationContext())
        manager.updateConfig(
            AdMobConfig(interstitialEnabled = false)
        )

        assertFalse(manager.canShowInterstitial())
    }

    @Test
    fun localAdFreeRewardIsVisibleBeforeSdkInitialization() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.getSharedPreferences("nsec_ad_free_reward", 0).edit().clear().commit()
        val bootKey = android.provider.Settings.Global.BOOT_COUNT
        val previousBoot = android.provider.Settings.Global.getString(context.contentResolver, bootKey)
        android.provider.Settings.Global.putInt(context.contentResolver, bootKey, 1)
        try {
            val manager = AdMobManager(context, initializeSdk = {})
            manager.updateConfig(AdMobConfig(rewardedPassMinutes = 45))
            manager.grantAdFreeReward()
            assertTrue(manager.config.value.adFreeUntilEpochMillis != null)
            assertFalse(manager.config.value.nativeEnabled)
            assertFalse(manager.config.value.rewardedEnabled)
        } finally {
            context.getSharedPreferences("nsec_ad_free_reward", 0).edit().clear().commit()
            android.provider.Settings.Global.putString(context.contentResolver, bootKey, previousBoot)
        }
    }

    @Test
    fun owedAdStateTransitions_coverAllRules() {
        val manager = AdMobManager(ApplicationProvider.getApplicationContext(), initializeSdk = { it() })
        manager.initialize()
        manager.updateConfig(AdMobConfig(interstitialEnabled = true, interstitialIntervalSeconds = 0))

        // 1. Not loaded -> fallback connect -> OWED_POST_CONNECT
        manager.onConnectTapAttempted(true)
        assertEquals(com.nsec.vpn.data.monetization.ConnectAdState.OWED_POST_CONNECT, manager.connectAdState)

        // 2. Disconnect clears owed
        manager.clearOwed("disconnected")
        assertEquals(com.nsec.vpn.data.monetization.ConnectAdState.SETTLED, manager.connectAdState)

        // 3. Remote disabled -> DISABLED
        manager.onConnectTapAttempted(false)
        assertEquals(com.nsec.vpn.data.monetization.ConnectAdState.DISABLED, manager.connectAdState)
    }
}
