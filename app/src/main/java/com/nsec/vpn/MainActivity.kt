package com.nsec.vpn

import android.Manifest
import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CardGiftcard
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nsec.vpn.core.network.ServiceLocator
import com.nsec.vpn.data.model.VpnState
import com.nsec.vpn.ui.navigation.Screen
import com.nsec.vpn.ui.screens.*
import com.nsec.vpn.ui.theme.*
import kotlinx.coroutines.launch
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.nsec.vpn.data.model.ServerStatus
import com.nsec.vpn.ui.components.VipAccessSheet
import com.nsec.vpn.ui.components.RewardOffer

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        val nativeSplash = installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val serviceLocator = try {
            (application as? NsecVpnApp)?.serviceLocator ?: ServiceLocator.getInstance(this)
        } catch (_: Throwable) {
            ServiceLocator.getInstance(this)
        }
        val vpnRepo = serviceLocator.vpnRepository
        val tunnelManager = serviceLocator.tunnelManager
        val adMobManager = serviceLocator.adMobManager
        val remoteConfigManager = serviceLocator.remoteConfigManager
        val playBillingManager = serviceLocator.playBillingManager

        // Restore only validated disk data before the first Home frame. Never hold splash for HTTP.
        val cacheDeadline = android.os.SystemClock.elapsedRealtime() + 250L
        nativeSplash.setKeepOnScreenCondition {
            !remoteConfigManager.cacheRestored.value && android.os.SystemClock.elapsedRealtime() < cacheDeadline
        }
        lifecycleScope.launch { remoteConfigManager.restoreCachedConfig() }

        lifecycleScope.launch { vpnRepo.refreshServers() }

        setContent {
            val themeMode by vpnRepo.themeMode.collectAsStateWithLifecycle()
            val adMobConfig by adMobManager.config.collectAsStateWithLifecycle()
            val remoteConfig by remoteConfigManager.config.collectAsStateWithLifecycle()
            val remoteConfigLoaded by remoteConfigManager.loaded.collectAsStateWithLifecycle()
            val remoteConfigError by remoteConfigManager.error.collectAsStateWithLifecycle()

            NsecVpnTheme(themeMode = themeMode) {
                val coroutineScope = rememberCoroutineScope()

                val vpnState by tunnelManager.vpnState.collectAsStateWithLifecycle()
                val operationError by tunnelManager.operationError.collectAsStateWithLifecycle()
                val connectedNode by tunnelManager.connectedNode.collectAsStateWithLifecycle()
                val serversLoading by vpnRepo.serversLoading.collectAsStateWithLifecycle()
                val usingCachedServers by vpnRepo.usingCachedServers.collectAsStateWithLifecycle()
                val serverListError by vpnRepo.serverListError.collectAsStateWithLifecycle()
                val servers by vpnRepo.servers.collectAsStateWithLifecycle()
                val selectedServer by vpnRepo.selectedServer.collectAsStateWithLifecycle()
                val userTier by vpnRepo.userTier.collectAsStateWithLifecycle()
                val rewardPending by vpnRepo.rewardPending.collectAsStateWithLifecycle()
                val rewardVerificationMessage by vpnRepo.rewardVerificationMessage.collectAsStateWithLifecycle()
                val activeDns by tunnelManager.activeDns.collectAsStateWithLifecycle()
                val selectedDns by vpnRepo.selectedDns.collectAsStateWithLifecycle()
                val splitTunnelingEnabled by vpnRepo.splitTunnelingEnabled.collectAsStateWithLifecycle()
                val autoConnectEnabled by vpnRepo.autoConnectEnabled.collectAsStateWithLifecycle()
                val installationId by vpnRepo.deviceIdentity.collectAsStateWithLifecycle()
                val excludedPackages by vpnRepo.excludedPackages.collectAsStateWithLifecycle()

                var currentTab by rememberSaveable(stateSaver = Saver<Screen, String>(save = { it.route }, restore = { route -> listOf(Screen.Home, Screen.Servers, Screen.SpeedTest, Screen.Settings).firstOrNull { it.route == route } ?: Screen.Home })) { mutableStateOf<Screen>(Screen.Home) }
                var activeSubScreen by rememberSaveable { mutableStateOf<String?>(null) }
                var isUserInitiatedConnect by rememberSaveable { mutableStateOf(false) }
                var isAdPreparing by remember { mutableStateOf(false) }
                var pendingConnectOnResume by remember { mutableStateOf(false) }

                var showVipModal by remember { mutableStateOf(false) }
                var showVipRequired by rememberSaveable { mutableStateOf(false) }
                var rewardBusy by remember { mutableStateOf(false) }
                var serverStatusNow by remember { mutableLongStateOf(System.currentTimeMillis()) }
                val lifecycleOwner = LocalLifecycleOwner.current
                val displayedServer = ServerStatus.current(servers, connectedNode?.nodeId, tunnelManager.activeServer ?: selectedServer)
                val rewardOffer = RewardOffer.from(remoteConfigLoaded, remoteConfig.rewardedEnabled,
                    remoteConfig.rewardedPassMinutes ?: 0, userTier, rewardPending,
                    failed = remoteConfigError != null, pendingDetail = rewardVerificationMessage)
                var showPromoDialog by remember { mutableStateOf(false) }
                var promoCodeInput by rememberSaveable { mutableStateOf("") }

                val notificationPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { _ -> }

                fun connectionBlockReason() = com.nsec.vpn.vpn.ConnectionEligibility.blockedReason(
                    remoteConfigLoaded, remoteConfig.maintenanceMode, remoteConfig.forceUpdate,
                    remoteConfig.minAppVersionCode, BuildConfig.VERSION_CODE)

                fun needsVipAccess(server: com.nsec.vpn.data.model.Server): Boolean {
                    vpnRepo.checkRewardedPassExpiry()
                    return com.nsec.vpn.ui.components.VipAccessGate.requiresVip(server, vpnRepo.userTier.value)
                }

                fun executeActualConnection(server: com.nsec.vpn.data.model.Server, dns: List<String>, excludedApps: Set<String>) {
                    tunnelManager.startConnect(
                        server = server,
                        dnsServers = dns,
                        excludedApps = excludedApps,
                        onNeedsPermission = {}
                    )
                }

                fun proceedWithConnectionAfterAd(server: com.nsec.vpn.data.model.Server, dns: List<String>, excludedApps: Set<String>) {
                    isAdPreparing = false
                    val isResumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                    if (isResumed) {
                        executeActualConnection(server, dns, excludedApps)
                    } else {
                        pendingConnectOnResume = true
                        android.util.Log.d("NsecAds", "Connection deferred until app returns to foreground")
                    }
                }

                fun startConnectWithAdCheck(server: com.nsec.vpn.data.model.Server, dns: List<String>, excludedApps: Set<String>, isUserInitiated: Boolean) {
                    if (!isUserInitiated) {
                        adMobManager.onConnectTapAttempted(false)
                        executeActualConnection(server, dns, excludedApps)
                        return
                    }

                    val isPremium = userTier != "FREE"
                    val adsEnabled = !isPremium && adMobConfig.interstitialEnabled
                    adMobManager.onConnectTapAttempted(adsEnabled)

                    val adReady = adsEnabled && adMobManager.canShowInterstitial() && adMobManager.isInterstitialReady()

                    if (adReady) {
                        isAdPreparing = true
                        adMobManager.showInterstitial(this@MainActivity) {
                            proceedWithConnectionAfterAd(server, dns, excludedApps)
                        }
                    } else {
                        executeActualConnection(server, dns, excludedApps)
                    }
                }

                val vpnPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.StartActivityForResult()
                ) { result ->
                    if (result.resultCode == Activity.RESULT_OK) {
                        connectionBlockReason()?.let { message ->
                            Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                            return@rememberLauncherForActivityResult
                        }
                        val server = selectedServer ?: servers.firstOrNull() ?: return@rememberLauncherForActivityResult
                        if (needsVipAccess(server)) {
                            isUserInitiatedConnect = false
                            showVipRequired = true
                            return@rememberLauncherForActivityResult
                        }
                        val dns = try { vpnRepo.dnsServersForConnection() } catch (error: IllegalArgumentException) {
                            Toast.makeText(this@MainActivity, error.message ?: "Invalid DNS Settings.", Toast.LENGTH_LONG).show()
                            return@rememberLauncherForActivityResult
                        }
                        val excludedApps = if (splitTunnelingEnabled) excludedPackages else emptySet()
                        startConnectWithAdCheck(server, dns, excludedApps, isUserInitiatedConnect)
                    } else {
                        isAdPreparing = false
                        Toast.makeText(this, "VPN Permission Is Required To Secure Your Connection.", Toast.LENGTH_SHORT).show()
                    }
                }

                fun startConnectInternal(isUserInitiated: Boolean) {
                    if (isAdPreparing || vpnState is VpnState.Connecting || vpnState is VpnState.Connected) return

                    connectionBlockReason()?.let { message ->
                        Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                        return
                    }
                    isUserInitiatedConnect = isUserInitiated
                    val server = selectedServer ?: servers.firstOrNull() ?: return
                    if (needsVipAccess(server)) {
                        isUserInitiatedConnect = false
                        showVipRequired = true
                        return
                    }
                    val dns = try { vpnRepo.dnsServersForConnection() } catch (error: IllegalArgumentException) {
                        Toast.makeText(this@MainActivity, error.message ?: "Invalid DNS Settings.", Toast.LENGTH_LONG).show()
                        return
                    }
                    val excludedApps = if (splitTunnelingEnabled) excludedPackages else emptySet()

                    val prepIntent = android.net.VpnService.prepare(this@MainActivity)
                    if (prepIntent != null) {
                        vpnPermissionLauncher.launch(prepIntent)
                    } else {
                        startConnectWithAdCheck(server, dns, excludedApps, isUserInitiated)
                    }
                }

                fun triggerConnectSequence(isUserInitiated: Boolean = true) {
                    when (vpnState) {
                        is VpnState.Connected, is VpnState.Connecting -> {
                            isUserInitiatedConnect = false
                            tunnelManager.disconnect()
                        }
                        is VpnState.Disconnected, is VpnState.Error -> {
                            startConnectInternal(isUserInitiated)
                        }
                        else -> {}
                    }
                }

                fun watchReward() {
                    if (rewardBusy || !rewardOffer.available) return
                    if (!adMobManager.isRewardedReady()) {
                        adMobManager.preloadRewarded(this@MainActivity)
                        Toast.makeText(this@MainActivity, "The Ad Is Loading. Please Try Again Shortly.", Toast.LENGTH_LONG).show()
                        return
                    }
                    rewardBusy = true
                    coroutineScope.launch {
                        try {
                            val ticket = vpnRepo.prepareReward()
                            showVipModal = false
                            var earned = false
                            var adFailed = false
                            adMobManager.showRewarded(
                                activity = this@MainActivity,
                                verificationTicket = ticket,
                                onRewarded = {
                                    earned = true
                                    coroutineScope.launch {
                                        try {
                                            vpnRepo.claimReward(ticket)
                                            adMobManager.grantAdFreeReward()
                                            Toast.makeText(this@MainActivity, "VIP Activated: Ad-Free And VIP Servers Unlocked.", Toast.LENGTH_LONG).show()
                                        } catch (error: kotlinx.coroutines.CancellationException) { throw error }
                                        catch (error: Exception) {
                                            Toast.makeText(this@MainActivity, error.message ?: "Could Not Confirm Your VIP Reward. We’ll Retry Automatically.", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                },
                                onError = { error ->
                                    adFailed = true
                                    Toast.makeText(this@MainActivity, error, Toast.LENGTH_LONG).show()
                                },
                                onAdDismissed = {
                                    rewardBusy = false
                                    if (!earned && !adFailed) Toast.makeText(this@MainActivity, "Complete The Rewarded Ad To Unlock VIP.", Toast.LENGTH_SHORT).show()
                                }
                            )
                        } catch (error: kotlinx.coroutines.CancellationException) { rewardBusy = false; throw error }
                        catch (error: Exception) {
                            rewardBusy = false
                            Toast.makeText(this@MainActivity, error.message ?: "Could Not Prepare The VIP Reward.", Toast.LENGTH_LONG).show()
                        }
                    }
                }

                LaunchedEffect(Unit) {
                    adMobManager.initialize()
                    val configRefresh = launch { remoteConfigManager.fetchRemoteConfig() }
                    vpnRepo.refreshServers()
                    configRefresh.join()
                    vpnRepo.retryPendingReward()
                    adMobManager.preloadInterstitial(this@MainActivity)
                    adMobManager.preloadRewarded(this@MainActivity)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    vpnRepo.checkRewardedPassExpiry()

                }

                LaunchedEffect(lifecycleOwner, rewardPending) {
                    if (rewardPending) lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        while (true) {
                            vpnRepo.retryPendingReward()
                            kotlinx.coroutines.delay(2_000)
                        }
                    }
                }

                LaunchedEffect(lifecycleOwner, currentTab, activeSubScreen) {
                    lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        while (true) {
                            remoteConfigManager.fetchRemoteConfig()
                            vpnRepo.checkRewardedPassExpiry()
                            kotlinx.coroutines.delay(if (currentTab == Screen.Home && activeSubScreen == null) 5_000 else 30_000)
                        }
                    }
                }

                LaunchedEffect(servers.isNotEmpty(), autoConnectEnabled, remoteConfigLoaded) {
                    if (servers.isNotEmpty() && autoConnectEnabled && remoteConfigLoaded && vpnState is VpnState.Disconnected) triggerConnectSequence(isUserInitiated = false)
                }

                LaunchedEffect(lifecycleOwner, currentTab) {
                    lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        while (true) {
                            vpnRepo.refreshServers(refreshLatency = false, force = currentTab == Screen.Servers, showLoading = false)
                            serverStatusNow = System.currentTimeMillis()
                            kotlinx.coroutines.delay(if (currentTab == Screen.Servers) 5_000 else 15_000)
                        }
                    }
                }

                LaunchedEffect(vpnState, connectedNode?.nodeId) {
                    if (vpnState is VpnState.Connected) vpnRepo.refreshServers(refreshLatency = false)
                }

                LaunchedEffect(currentTab) {
                    if (currentTab == Screen.Servers) {
                        vpnRepo.refreshServers()
                    }
                }

                LaunchedEffect(operationError) {
                    operationError?.let { Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show() }
                }

                LaunchedEffect(remoteConfigError) {
                    remoteConfigError?.let { Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show() }
                }

                LaunchedEffect(lifecycleOwner) {
                    lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        adMobManager.preloadInterstitial(this@MainActivity)
                        if (pendingConnectOnResume) {
                            pendingConnectOnResume = false
                            val server = selectedServer ?: servers.firstOrNull()
                            if (server != null && vpnState is VpnState.Disconnected) {
                                val dns = try { vpnRepo.dnsServersForConnection() } catch (_: Exception) { emptyList() }
                                val excludedApps = if (splitTunnelingEnabled) excludedPackages else emptySet()
                                executeActualConnection(server, dns, excludedApps)
                            }
                        }
                    }
                }

                LaunchedEffect(vpnState) {
                    when (vpnState) {
                        is VpnState.Connected -> {
                            if (isUserInitiatedConnect) {
                                isUserInitiatedConnect = false
                                currentTab = Screen.Home
                                activeSubScreen = "connected"
                            }
                        }
                        is VpnState.Disconnected, is VpnState.Error -> {
                            if (activeSubScreen == "connected") {
                                activeSubScreen = null
                            }
                        }
                        else -> {}
                    }
                }

                BackHandler(enabled = activeSubScreen != null || currentTab != Screen.Home) {
                    if (activeSubScreen != null) {
                        activeSubScreen = null
                    } else if (currentTab != Screen.Home) {
                        currentTab = Screen.Home
                    }
                }

                val tabStateHolder = rememberSaveableStateHolder()
                Scaffold(
                    bottomBar = {
                        if (activeSubScreen == null || activeSubScreen == "connected") {
                            NavigationBar(
                                containerColor = MaterialTheme.colorScheme.surface,
                                tonalElevation = 6.dp
                            ) {
                                listOf(Screen.Home, Screen.Servers, Screen.SpeedTest, Screen.Settings).forEach { screen ->
                                    val isSelected = currentTab == screen
                                    NavigationBarItem(
                                        selected = isSelected,
                                        onClick = { activeSubScreen = null; currentTab = screen },
                                        icon = {
                                            Icon(
                                                imageVector = screen.icon,
                                                contentDescription = screen.title
                                            )
                                        },
                                        label = {
                                            Text(
                                                text = screen.title,
                                                fontSize = 11.sp,
                                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                            )
                                        },
                                        colors = NavigationBarItemDefaults.colors(
                                            selectedIconColor = MaterialTheme.colorScheme.primary,
                                            selectedTextColor = MaterialTheme.colorScheme.primary,
                                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                            indicatorColor = MaterialTheme.colorScheme.primaryContainer
                                        ),
                                        modifier = Modifier.testTag("nav_${screen.route}")
                                    )
                                }
                            }
                        }
                    },
                    contentWindowInsets = WindowInsets.safeDrawing,
                    containerColor = MaterialTheme.colorScheme.background
                ) { innerPadding ->
                    Box(modifier = Modifier.padding(innerPadding).consumeWindowInsets(innerPadding)) {
                        val stateKey = if (activeSubScreen == "connected") Screen.Home.route else activeSubScreen ?: currentTab.route
                        tabStateHolder.SaveableStateProvider(stateKey) {
                        val showHome = activeSubScreen == "connected" || (activeSubScreen == null && currentTab == Screen.Home)
                        if (showHome) {
                            com.nsec.vpn.ui.components.HomeConnectionHost(
                                showConnection = activeSubScreen == "connected",
                                home = { visible ->
                                    HomeScreen(
                                        vpnState = vpnState,
                                        tunnelManager = tunnelManager,
                                        selectedServer = displayedServer,
                                        userTier = userTier,
                                        adMobConfig = adMobConfig,
                                        nativeAdManager = adMobManager.nativeAdManager,
                                        announcementTitle = if (remoteConfig.announcementActive) remoteConfig.announcementTitle else null,
                                        announcementBody = if (remoteConfig.announcementActive) remoteConfig.announcementBody else null,
                                        onToggleVpn = { triggerConnectSequence(isUserInitiated = true) },
                                        onNavigateToServers = { currentTab = Screen.Servers },
                                        onNavigateToConnected = { currentTab = Screen.Home; activeSubScreen = "connected" },
                                        onUpgradeClicked = { showVipModal = true },
                                        rewardOffer = rewardOffer,
                                        rewardBusy = rewardBusy,
                                        onWatchReward = { watchReward() },
                                        serverStatusNow = serverStatusNow,
                                        isVisible = visible,
                                        isAdPreparing = isAdPreparing
                                    )
                                },
                                connection = {
                                    com.nsec.vpn.ui.components.LiveTunnelStats(tunnelManager.vpnStats) { connectionStats ->
                                    ConnectedScreen(
                                        vpnState = vpnState,
                                        vpnStats = connectionStats,
                                        connectedNode = connectedNode,
                                        selectedServer = displayedServer,
                                        userTier = userTier,
                                        onDisconnect = {
                                            isUserInitiatedConnect = false
                                            tunnelManager.disconnect()
                                            currentTab = Screen.Home
                                            activeSubScreen = null
                                        },
                                        onBackToHome = { activeSubScreen = null; currentTab = Screen.Home },
                                        nativeAdContent = {
                                            com.nsec.vpn.ui.components.SmartNativeAd(
                                                nativeAdManager = adMobManager.nativeAdManager,
                                                adMobConfig = adMobConfig,
                                                userTier = userTier,
                                                vpnState = vpnState,
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                        }
                                    )
                                    }
                                }
                            )
                        } else when (activeSubScreen) {
                            "split_tunnel" -> {
                                SplitTunnelScreen(
                                    excludedPackages = excludedPackages,
                                    onTogglePackage = {
                                        vpnRepo.togglePackageExclusion(it)
                                        tunnelManager.updateExcludedApps(if (splitTunnelingEnabled) vpnRepo.excludedPackages.value else emptySet())
                                    },
                                    onBack = { activeSubScreen = null }
                                )
                            }
                            "troubleshoot" -> {
                                TroubleshootScreen(
                                    onBack = { activeSubScreen = null }
                                )
                            }
                            "legal" -> {
                                LegalScreen(
                                    onBack = { activeSubScreen = null }
                                )
                            }
                            "debug_diagnostics" -> {
                                if (com.nsec.vpn.BuildConfig.DEBUG) DebugDiagnosticsScreen(
                                    onBack = { activeSubScreen = null }
                                )
                            }
                            else -> {
                                when (currentTab) {
                                    Screen.Home -> Unit
                                    Screen.Servers -> {
                                        ServerListScreen(
                                            servers = servers,
                                            vpnState = vpnState,
                                            isLoading = serversLoading,
                                            usingCache = usingCachedServers,
                                            errorMessage = serverListError,
                                            selectedServer = displayedServer,
                                            userTier = userTier,
                                            adMobConfig = adMobConfig,
                                            nativeAdManager = adMobManager.nativeAdManager,
                                            onSelectServer = { server ->
                                                vpnRepo.selectServer(server)
                                                currentTab = Screen.Home
                                            },
                                            onAutoSelectBest = {
                                                vpnRepo.selectBestServer()
                                                currentTab = Screen.Home
                                            },
                                            onToggleFavorite = { vpnRepo.toggleFavorite(it) },
                                            onRefreshPings = {
                                                coroutineScope.launch { vpnRepo.refreshServers(force = true) }
                                            },
                                            onUpgradeRequired = { showVipRequired = true }
                                        )
                                    }
                                    Screen.SpeedTest -> {
                                        SpeedTestScreen(
                                            currentServer = selectedServer,
                                            userTier = userTier,
                                            adMobConfig = adMobConfig,
                                            nativeAdManager = adMobManager.nativeAdManager
                                        )
                                    }
                                    Screen.Settings -> {
                                        SettingsScreen(
                                            themeMode = themeMode,
                                            onSelectThemeMode = { vpnRepo.setThemeMode(it) },
                                            selectedDns = selectedDns,
                                            onSelectDns = { provider ->
                                                try { vpnRepo.setDns(provider); tunnelManager.updateDns(vpnRepo.dnsServersForConnection()); Toast.makeText(this@MainActivity, com.nsec.vpn.ui.components.DnsFeedback.saved(vpnState), Toast.LENGTH_SHORT).show() }
                                                catch (e: IllegalArgumentException) { Toast.makeText(this@MainActivity, e.message, Toast.LENGTH_LONG).show() }
                                            },
                                            customDns = vpnRepo.customDns(),
                                            activeDns = activeDns,
                                            vpnState = vpnState,
                                            onCustomDns = { raw -> vpnRepo.setCustomDns(raw); tunnelManager.updateDns(vpnRepo.dnsServersForConnection()); Toast.makeText(this@MainActivity, com.nsec.vpn.ui.components.DnsFeedback.saved(vpnState), Toast.LENGTH_SHORT).show() },
                                            splitTunnelingEnabled = splitTunnelingEnabled,
                                            onToggleSplitTunneling = {
                                                vpnRepo.setSplitTunneling(it)
                                                tunnelManager.updateExcludedApps(if (it) vpnRepo.excludedPackages.value else emptySet())
                                            },
                                            autoConnectEnabled = autoConnectEnabled,
                                            onToggleAutoConnect = { vpnRepo.setAutoConnect(it) },
                                            onOpenSplitTunnelApps = { activeSubScreen = "split_tunnel" },
                                            onOpenTroubleshooting = { activeSubScreen = "troubleshoot" },
                                            onOpenPrivacyPolicy = { activeSubScreen = "legal" },
                                            onRedeemPromoCode = { showPromoDialog = true },
                                            supportEmail = remoteConfig.supportEmail,
                                            onRestorePurchases = {
                                                vpnRepo.refreshVerifiedEntitlement()
                                                try { playBillingManager.restorePurchases() }
                                                finally { vpnRepo.refreshVerifiedEntitlement() }
                                            },
                                            deviceId = installationId,
                                            onRecoveryStatus = { vpnRepo.recoveryConfigured() },
                                            onSetRecoveryPin = { pin, oldPin -> vpnRepo.setRecoveryPin(pin, oldPin) },
                                            onRecoverDevice = { id, pin ->
                                                require(vpnState !is VpnState.Connected && vpnState !is VpnState.Connecting && vpnState !is VpnState.Disconnecting) { "Disconnect The VPN Before Restoring A Device." }
                                                vpnRepo.recoverDevice(id, pin)
                                            },
                                            onRequestServer = { country, city, note -> vpnRepo.requestServer(country, city, note) },
                                            onOpenDebugDiagnostics = { activeSubScreen = "debug_diagnostics" }
                                        )
                                    }
                                }
                            }
                        }
                        }
                    }
                }

                if (showVipRequired) {
                    com.nsec.vpn.ui.components.VipRequiredDialog(
                        rewardEnabled = rewardOffer.available && !rewardBusy,
                        onDismiss = { showVipRequired = false },
                        onPurchase = { showVipRequired = false; showVipModal = true },
                        onWatchAd = { showVipRequired = false; watchReward() },
                        rewardDetail = rewardOffer.detail.takeIf { it.isNotBlank() }
                    )
                }
                if (showVipModal) {
                    VipAccessSheet(
                        offer = rewardOffer,
                        busy = rewardBusy,
                        onDismiss = { showVipModal = false },
                        onWatchReward = { watchReward() },
                        onPurchase = { productId ->
                            showVipModal = false
                            coroutineScope.launch {
                                playBillingManager.launchPurchase(
                                    activity = this@MainActivity,
                                    productId = productId,
                                    onSuccess = {
                                        coroutineScope.launch {
                                            try { vpnRepo.refreshVerifiedEntitlement() }
                                            catch (error: kotlinx.coroutines.CancellationException) { throw error }
                                            catch (_: Exception) { Toast.makeText(this@MainActivity, "Purchase Verified; Entitlement Refresh Pending", Toast.LENGTH_LONG).show() }
                                        }
                                    },
                                    onError = { error -> Toast.makeText(this@MainActivity, error, Toast.LENGTH_LONG).show() }
                                )
                            }
                        }
                    )
                }

                if (showPromoDialog) {
                    AlertDialog(
                        onDismissRequest = { showPromoDialog = false },
                        containerColor = MaterialTheme.colorScheme.surface,
                        title = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.CardGiftcard, contentDescription = null, tint = PrimaryBlue)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Redeem Promo Code", color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold)
                            }
                        },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Enter Your Invite Or Promotional Code To Unlock Premium Access.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                                OutlinedTextField(
                                    value = promoCodeInput,
                                    onValueChange = { promoCodeInput = it },
                                    placeholder = { Text("Enter Promo Code", color = MaterialTheme.colorScheme.onSurfaceVariant) },
                                    singleLine = true,
                                    shape = RoundedCornerShape(10.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedContainerColor = MaterialTheme.colorScheme.surface,
                                        unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                                        focusedBorderColor = PrimaryBlue,
                                        unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                                        focusedTextColor = MaterialTheme.colorScheme.onSurface,
                                        unfocusedTextColor = MaterialTheme.colorScheme.onSurface
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        },
                        confirmButton = {
                            Button(
                                onClick = {
                                    showPromoDialog = false
                                    if (promoCodeInput.trim().isNotEmpty()) {
                                        coroutineScope.launch {
                                            try {
                                                vpnRepo.redeemPromo(promoCodeInput)
                                                Toast.makeText(this@MainActivity, "Promo Redeemed. Premium Access Is Active.", Toast.LENGTH_LONG).show()
                                                promoCodeInput = ""
                                            } catch (error: Exception) {
                                                Toast.makeText(this@MainActivity, error.message ?: "Could Not Redeem Code", Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue)
                            ) {
                                Text("Redeem")
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { showPromoDialog = false }) {
                                Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    )
                }
            }
        }
    }
}
