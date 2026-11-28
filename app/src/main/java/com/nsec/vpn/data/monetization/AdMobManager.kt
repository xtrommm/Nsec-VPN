package com.nsec.vpn.data.monetization

import android.app.Activity
import android.content.Context
import android.util.Log
import androidx.core.content.edit
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.RequestConfiguration
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import com.google.android.gms.ads.rewarded.RewardedAd
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AdMobConfig(
    val bannerEnabled: Boolean = true,
    val nativeEnabled: Boolean = true,
    val interstitialEnabled: Boolean = true,
    val interstitialIntervalSeconds: Int = 120,
    val rewardedEnabled: Boolean = true,
    val appOpenEnabled: Boolean = false,
    val testMode: Boolean = true,
    val bannerAdUnitId: String = "ca-app-pub-3940256099942544/6300978111",
    val nativeAdUnitId: String = "ca-app-pub-3940256099942544/2247696110",
    val interstitialAdUnitId: String = "ca-app-pub-3940256099942544/1033173712",
    val rewardedAdUnitId: String = "ca-app-pub-3940256099942544/5224354917",
    val rewardedPassMinutes: Int = 30,
    val adFreeUntilEpochMillis: Long? = null,
    val appOpenAdUnitId: String = "ca-app-pub-3940256099942544/9257395921"
)

enum class ConnectAdState {
    DISABLED,
    SHOWN_PRE_CONNECT,
    OWED_POST_CONNECT,
    SETTLED
}

class AdMobManager(private val context: Context, private val initializeSdk: ((() -> Unit) -> Unit)? = null) {
    val nativeAdManager = NativeAdManager(context)
    private val _config = MutableStateFlow(AdMobConfig(
        bannerEnabled = com.nsec.vpn.BuildConfig.DEBUG, nativeEnabled = com.nsec.vpn.BuildConfig.DEBUG,
        interstitialEnabled = com.nsec.vpn.BuildConfig.DEBUG, rewardedEnabled = com.nsec.vpn.BuildConfig.DEBUG,
        testMode = com.nsec.vpn.BuildConfig.DEBUG
    ))
    val config: StateFlow<AdMobConfig> = _config.asStateFlow()

    private var baseConfig = _config.value
    private var sdkInitialized = false
    private var sdkInitializationStarted = false
    private var configGeneration = 0
    private val rewardPrefs = context.getSharedPreferences("nsec_ad_free_reward", Context.MODE_PRIVATE)
    private val rewardHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val expiryCheck = object : Runnable {
        override fun run() { refreshAdFreeConfig() }
    }

    private var lastInterstitialTimeMs: Long = 0
    private var interstitialAd: InterstitialAd? = null
    private var isPreloadingInterstitial = false

    var connectAdState = ConnectAdState.SETTLED
        private set
    private val settleGuard = java.util.concurrent.atomic.AtomicBoolean(false)
    private val owedHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var owedTimeoutRunnable: Runnable? = null
    private var postConnectCallback: (() -> Unit)? = null
    private var activityProvider: (() -> Activity?)? = null

    private var rewardedAd: RewardedAd? = null
    private var isPreloadingRewarded = false

    init {
        refreshAdFreeConfig()
    }

    @Volatile var isPaused: Boolean = false
        private set

    fun setPaused(paused: Boolean) {
        isPaused = paused
        nativeAdManager.setPaused(paused)
        if (paused) {
            Log.d("NsecAds", "ad_manager_paused")
            isPreloadingInterstitial = false
            isPreloadingRewarded = false
        } else {
            Log.d("NsecAds", "ad_manager_unpaused")
            if (sdkInitialized) {
                preloadInterstitial()
                preloadRewarded()
            }
        }
    }

    fun setPostConnectContext(activityProvider: () -> Activity?, callback: () -> Unit) {
        this.activityProvider = activityProvider
        this.postConnectCallback = callback
    }

    fun onConnectTapAttempted(isAdsEnabled: Boolean) {
        if (isPaused || !isAdsEnabled || !_config.value.interstitialEnabled) {
            connectAdState = ConnectAdState.DISABLED
            Log.d("NsecAds", "connect_tap(disabled)")
            return
        }
        val ready = isInterstitialReady() && canShowInterstitial()
        Log.d("NsecAds", "connect_tap(ad_state=${if (ready) "loaded" else "null"}, ad_mode=${if (com.nsec.vpn.BuildConfig.DEBUG) "test" else "real"})")
        if (ready) {
            connectAdState = ConnectAdState.SHOWN_PRE_CONNECT
        } else {
            setOwedPostConnect("not_loaded_fallback")
        }
    }

    fun setOwedPostConnect(reason: String) {
        if (connectAdState == ConnectAdState.DISABLED) return
        connectAdState = ConnectAdState.OWED_POST_CONNECT
        settleGuard.set(false)
        Log.d("NsecAds", "owed_set(reason=$reason)")
        owedTimeoutRunnable?.let { owedHandler.removeCallbacks(it) }
        val runnable = Runnable {
            if (connectAdState == ConnectAdState.OWED_POST_CONNECT) {
                Log.d("NsecAds", "post_connect_skipped(reason=not_loaded_timeout)")
                clearOwed("not_loaded_timeout")
            }
        }
        owedTimeoutRunnable = runnable
        owedHandler.postDelayed(runnable, 30_000L)
    }

    fun clearOwed(reason: String) {
        connectAdState = ConnectAdState.SETTLED
        owedTimeoutRunnable?.let { owedHandler.removeCallbacks(it) }
        Log.d("NsecAds", "owed_cleared(reason=$reason)")
    }

    fun evaluateOwedAd(activity: Activity, onSettle: () -> Unit) {
        Log.d("NsecAds", "connected_event(owed_state=$connectAdState)")
        if (connectAdState == ConnectAdState.OWED_POST_CONNECT) {
            if (isInterstitialReady() && canShowInterstitial()) {
                if (settleGuard.compareAndSet(false, true)) {
                    owedTimeoutRunnable?.let { owedHandler.removeCallbacks(it) }
                    Log.d("NsecAds", "post_connect_show")
                    showOwedInterstitial(activity, onSettle)
                    return
                }
            } else {
                Log.d("NsecAds", "ad_loaded(owed_state=$connectAdState) -> not ready yet, waiting for onAdLoaded")
            }
        } else {
            val reason = when (connectAdState) {
                ConnectAdState.SHOWN_PRE_CONNECT -> "shown_pre"
                ConnectAdState.DISABLED -> "disabled"
                else -> "settled"
            }
            Log.d("NsecAds", "post_connect_skipped(reason=$reason)")
        }
        onSettle()
    }

    private fun showOwedInterstitial(activity: Activity, onSettle: () -> Unit) {
        val ad = interstitialAd
        if (ad == null || activity.isFinishing || activity.isDestroyed) {
            connectAdState = ConnectAdState.SETTLED
            Log.w("NsecAds", "post_connect_show_failed (ad null or activity finishing)")
            onSettle()
            preloadInterstitial(activity)
            return
        }

        try {
            ad.fullScreenContentCallback = object : FullScreenContentCallback() {
                override fun onAdDismissedFullScreenContent() {
                    recordInterstitialShown()
                    interstitialAd = null
                    connectAdState = ConnectAdState.SETTLED
                    onSettle()
                    preloadInterstitial(activity)
                }

                override fun onAdFailedToShowFullScreenContent(adError: AdError) {
                    interstitialAd = null
                    connectAdState = ConnectAdState.SETTLED
                    Log.w("NsecAds", "post_connect_show_failed (${adError.message})")
                    onSettle()
                    preloadInterstitial(activity)
                }

                override fun onAdShowedFullScreenContent() {
                    interstitialAd = null
                    preloadInterstitial(activity)
                }
            }
            ad.show(activity)
        } catch (e: Throwable) {
            interstitialAd = null
            connectAdState = ConnectAdState.SETTLED
            Log.w("NsecAds", "post_connect_show_failed (${e.message})")
            onSettle()
            preloadInterstitial(activity)
        }
    }

    /** Explicit, idempotent SDK initialization; no UMP form or inferred consent state. */
    fun initialize() {
        if (sdkInitializationStarted) return
        sdkInitializationStarted = true
        val ready = {
            val finish = Runnable {
                sdkInitialized = true
                refreshAdFreeConfig()
                preloadInterstitial()
                preloadRewarded()
            }
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) finish.run()
            else rewardHandler.post(finish)
            Unit
        }
        if (initializeSdk != null) {
            try { initializeSdk.invoke(ready) }
            catch (_: Exception) { sdkInitializationStarted = false }
        } else {
            // Google recommends initialization off the UI thread. Ad requests remain on Main.
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                try {
                    if (com.nsec.vpn.BuildConfig.DEBUG) {
                        MobileAds.setRequestConfiguration(RequestConfiguration.Builder()
                            .setTestDeviceIds(listOf(AdRequest.DEVICE_ID_EMULATOR)).build())
                    }
                    MobileAds.initialize(context) { ready() }
                } catch (_: Exception) {
                    rewardHandler.post { sdkInitializationStarted = false }
                }
            }
        }
        refreshAdFreeConfig()
    }

    fun updateConfig(newConfig: AdMobConfig) {
        if (baseConfig != newConfig) {
            configGeneration++
            interstitialAd = null
            rewardedAd = null
            isPreloadingInterstitial = false
            isPreloadingRewarded = false
        }
        baseConfig = newConfig
        refreshAdFreeConfig()
    }

    fun grantAdFreeReward() {
        val minutes = baseConfig.rewardedPassMinutes.coerceIn(1, 1440)
        val now = System.currentTimeMillis()
        val boot = android.provider.Settings.Global.getInt(context.contentResolver,
            android.provider.Settings.Global.BOOT_COUNT, -1)
        rewardPrefs.edit {
            putLong("grantedWall", now)
            putLong("expiresWall", now + minutes * 60000L)
            putLong("expiresElapsed", android.os.SystemClock.elapsedRealtime() + minutes * 60000L)
            putInt("boot", boot)
        }
        refreshAdFreeConfig()
    }

    private fun refreshAdFreeConfig() {
        rewardHandler.removeCallbacks(expiryCheck)
        val wasActive = _config.value.adFreeUntilEpochMillis != null
        val active = AdFreeRewardClock.active(rewardPrefs.getLong("grantedWall", 0),
            rewardPrefs.getLong("expiresWall", 0), rewardPrefs.getLong("expiresElapsed", 0),
            rewardPrefs.getInt("boot", -1), android.provider.Settings.Global.getInt(context.contentResolver,
                android.provider.Settings.Global.BOOT_COUNT, -1), System.currentTimeMillis(),
            android.os.SystemClock.elapsedRealtime())
        val entitlementConfig = if (active) baseConfig.copy(bannerEnabled = false, nativeEnabled = false,
            interstitialEnabled = false, appOpenEnabled = false,
            adFreeUntilEpochMillis = rewardPrefs.getLong("expiresWall", 0)) else baseConfig
        val config = if (!sdkInitialized) entitlementConfig.copy(bannerEnabled = false, nativeEnabled = false,
            interstitialEnabled = false, rewardedEnabled = false, appOpenEnabled = false) else entitlementConfig
        _config.value = config
        nativeAdManager.configure(config.nativeAdUnitId, config.nativeEnabled)
        if (active) {
            if (!wasActive) {
                configGeneration++
                isPreloadingInterstitial = false
                isPreloadingRewarded = false
                rewardedAd = null
            }
            interstitialAd = null
            val remaining = minOf(rewardPrefs.getLong("expiresElapsed", 0) - android.os.SystemClock.elapsedRealtime(),
                rewardPrefs.getLong("expiresWall", 0) - System.currentTimeMillis())
            rewardHandler.postDelayed(expiryCheck, remaining.coerceIn(1, 60_000))
        } else if (wasActive) {
            preloadInterstitial()
        }
    }

    fun canShowInterstitial(): Boolean {
        if (isPaused || !_config.value.interstitialEnabled) return false
        val now = System.currentTimeMillis()
        val intervalMs = _config.value.interstitialIntervalSeconds * 1000L
        return (now - lastInterstitialTimeMs) >= intervalMs
    }

    fun recordInterstitialShown() {
        lastInterstitialTimeMs = System.currentTimeMillis()
    }

    fun isInterstitialReady(): Boolean = interstitialAd != null
    fun isRewardedReady(): Boolean = rewardedAd != null

    fun setInterstitialAdForTesting(ad: InterstitialAd?) {
        interstitialAd = ad
    }

    fun setRewardedAdForTesting(ad: RewardedAd?) {
        rewardedAd = ad
    }

    fun preloadInterstitial(appContext: Context = context) {
        if (isPaused || interstitialAd != null || isPreloadingInterstitial) return
        if (!_config.value.interstitialEnabled) return

        isPreloadingInterstitial = true
        val generation = configGeneration
        Log.d("NsecAds", "load_started (unitId=${_config.value.interstitialAdUnitId})")
        Log.d("NsecAds", "ad_reloaded")
        try {
            val adRequest = AdRequests.create()
            InterstitialAd.load(
                appContext.applicationContext,
                _config.value.interstitialAdUnitId,
                adRequest,
                object : InterstitialAdLoadCallback() {
                    override fun onAdLoaded(ad: InterstitialAd) {
                        if (generation != configGeneration || !_config.value.interstitialEnabled) return
                        Log.d("NsecAds", "load_ok")
                        Log.d("NsecAds", "ad_loaded")
                        interstitialAd = ad
                        isPreloadingInterstitial = false
                        Log.d("NsecAds", "ad_loaded(owed_state=$connectAdState)")
                        if (connectAdState == ConnectAdState.OWED_POST_CONNECT) {
                            activityProvider?.invoke()?.let { act ->
                                postConnectCallback?.let { cb ->
                                    evaluateOwedAd(act, cb)
                                }
                            }
                        }
                    }

                    override fun onAdFailedToLoad(loadAdError: LoadAdError) {
                        if (generation != configGeneration) return
                        Log.w("NsecAds", "load_failed (code=${loadAdError.code}, message=${loadAdError.message}, domain=${loadAdError.domain})")
                        interstitialAd = null
                        isPreloadingInterstitial = false
                    }
                }
            )
        } catch (e: Throwable) {
            Log.e("NsecAds", "load_failed (exception=${e.message})")
            isPreloadingInterstitial = false
        }
    }

    fun showInterstitial(activity: Activity, onAdDismissed: () -> Unit) {
        if (isPaused) {
            onAdDismissed()
            return
        }
        val ad = interstitialAd
        val isLoaded = ad != null
        val adMode = if (com.nsec.vpn.BuildConfig.DEBUG || _config.value.interstitialAdUnitId.startsWith("ca-app-pub-3940256099942544")) "test" else "real"
        Log.d("NsecAds", "ad_state: loaded=$isLoaded, ad_mode=$adMode")

        val canShow = isLoaded && canShowInterstitial() && !activity.isFinishing && !activity.isDestroyed
        if (!canShow) {
            Log.d("NsecAds", "fallback_connect (ad_state: loaded=$isLoaded, canShow=${canShowInterstitial()})")
            Log.d("NsecAds", "connect_triggered")
            interstitialAd = null
            onAdDismissed()
            preloadInterstitial(activity)
            return
        }

        Log.d("NsecAds", "show_requested")
        val triggered = java.util.concurrent.atomic.AtomicBoolean(false)
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val watchdog = Runnable {
            if (triggered.compareAndSet(false, true)) {
                Log.w("NsecAds", "show_failed (watchdog_timeout)")
                Log.d("NsecAds", "connect_triggered")
                interstitialAd = null
                onAdDismissed()
                preloadInterstitial(activity)
            }
        }
        handler.postDelayed(watchdog, 5000L)

        try {
            ad.fullScreenContentCallback = object : FullScreenContentCallback() {
                override fun onAdDismissedFullScreenContent() {
                    handler.removeCallbacks(watchdog)
                    recordInterstitialShown()
                    interstitialAd = null
                    if (triggered.compareAndSet(false, true)) {
                        Log.d("NsecAds", "dismissed")
                        Log.d("NsecAds", "connect_triggered")
                        onAdDismissed()
                    }
                    preloadInterstitial(activity)
                }

                override fun onAdFailedToShowFullScreenContent(adError: AdError) {
                    handler.removeCallbacks(watchdog)
                    interstitialAd = null
                    if (triggered.compareAndSet(false, true)) {
                        Log.w("NsecAds", "show_failed (${adError.message})")
                        Log.d("NsecAds", "connect_triggered")
                        setOwedPostConnect("pre_show_failed")
                        onAdDismissed()
                    }
                    preloadInterstitial(activity)
                }

                override fun onAdShowedFullScreenContent() {
                    interstitialAd = null
                    preloadInterstitial(activity)
                }
            }
            ad.show(activity)
        } catch (e: Throwable) {
            handler.removeCallbacks(watchdog)
            interstitialAd = null
            if (triggered.compareAndSet(false, true)) {
                Log.w("NsecAds", "show_failed (${e.message})")
                Log.d("NsecAds", "connect_triggered")
                setOwedPostConnect("pre_show_exception")
                onAdDismissed()
            }
            preloadInterstitial(activity)
        }
    }

    fun preloadRewarded(appContext: Context = context) {
        if (isPaused || rewardedAd != null || isPreloadingRewarded) return
        if (!_config.value.rewardedEnabled) return

        isPreloadingRewarded = true
        val generation = configGeneration
        try {
            val adRequest = AdRequests.create()
            RewardedAd.load(
                appContext.applicationContext,
                _config.value.rewardedAdUnitId,
                adRequest,
                object : RewardedAdLoadCallback() {
                    override fun onAdLoaded(ad: RewardedAd) {
                        if (generation != configGeneration || !_config.value.rewardedEnabled) return
                        rewardedAd = ad
                        isPreloadingRewarded = false
                    }

                    override fun onAdFailedToLoad(loadAdError: LoadAdError) {
                        if (generation != configGeneration) return
                        rewardedAd = null
                        isPreloadingRewarded = false
                    }
                }
            )
        } catch (_: Throwable) {
            isPreloadingRewarded = false
        }
    }

    fun showRewarded(activity: Activity, onRewarded: () -> Unit, onAdDismissed: () -> Unit, verificationTicket: String? = null, onError: (String) -> Unit = {}) {
        if (isPaused) {
            onError("Ads paused")
            onAdDismissed()
            return
        }
        val ad = rewardedAd
        if (ad == null || activity.isFinishing || activity.isDestroyed) {
            rewardedAd = null
            onError("The reward ad is not ready. Please try again shortly.")
            onAdDismissed()
            preloadRewarded(activity)
            return
        }

        try {
            ad.fullScreenContentCallback = object : FullScreenContentCallback() {
                override fun onAdDismissedFullScreenContent() {
                    rewardedAd = null
                    onAdDismissed()
                    preloadRewarded(activity)
                }

                override fun onAdFailedToShowFullScreenContent(adError: AdError) {
                    rewardedAd = null
                    onError("Could not show the reward ad. Please try again.")
                    onAdDismissed()
                    preloadRewarded(activity)
                }
            }

            val deviceId = com.nsec.vpn.core.network.ServiceLocator.getInstance(activity).keyStoreManager.getOrCreateDeviceId()
            val verification = com.google.android.gms.ads.rewarded.ServerSideVerificationOptions.Builder().setUserId(deviceId)
            verificationTicket?.let { verification.setCustomData(it) }
            ad.setServerSideVerificationOptions(verification.build())
            ad.show(activity) { _ ->
                onRewarded()
            }
        } catch (_: Throwable) {
            rewardedAd = null
            onError("Could not show the reward ad. Please try again.")
            onAdDismissed()
            preloadRewarded(activity)
        }
    }
}
