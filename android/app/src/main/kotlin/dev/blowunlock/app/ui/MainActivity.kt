package dev.blowunlock.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.blowunlock.app.R
import dev.blowunlock.app.data.DeviceStore
import dev.blowunlock.app.data.EventLogStore
import dev.blowunlock.app.data.PairedPc
import dev.blowunlock.app.data.PromptPosition
import dev.blowunlock.app.network.BluetoothUnlockServer
import dev.blowunlock.app.network.PairingDraft
import dev.blowunlock.app.network.RelaySessionClient
import dev.blowunlock.app.security.SecureKeyVault
import dev.blowunlock.app.service.ConnectionStatus
import dev.blowunlock.app.service.FcmRegistrar
import dev.blowunlock.app.service.RelayWakeService
import dev.blowunlock.app.service.UnlockPromptLauncher
import dev.blowunlock.app.ui.theme.BlowUnlockTheme
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val vault = SecureKeyVault()
    private lateinit var store: DeviceStore
    private val relayClient = RelaySessionClient()
    private var pendingBtPermissionCallback: ((Boolean) -> Unit)? = null
    private var pendingOverlayPermissionCallback: ((Boolean) -> Unit)? = null
    private var pendingGoogleServicesCallback: ((String?) -> Unit)? = null

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val btPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        pendingBtPermissionCallback?.invoke(granted)
        pendingBtPermissionCallback = null
    }

    private val overlayPermLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val granted = Settings.canDrawOverlays(this)
        pendingOverlayPermissionCallback?.invoke(granted)
        pendingOverlayPermissionCallback = null
    }

    private val googleServicesPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val content = uri?.let {
            try {
                contentResolver.openInputStream(it)?.bufferedReader(Charsets.UTF_8)?.use { r -> r.readText() }
            } catch (_: Exception) {
                null
            }
        }
        pendingGoogleServicesCallback?.invoke(content)
        pendingGoogleServicesCallback = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        EventLogStore.init(applicationContext)
        store = DeviceStore(applicationContext, vault)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        setContent {
            BlowUnlockTheme {
                MainScreen(
                    store = store,
                    relayClient = relayClient,
                    initialFcmSupported = FcmRegistrar.ensureInitialized(this),
                    onSyncService = { syncBackgroundService() },
                    onReconnectService = { sendServiceAction(RelayWakeService.ACTION_RECONNECT) },
                    onPingWs = { sendServiceAction(RelayWakeService.ACTION_PING) },
                    onRetryBt = { sendServiceAction(RelayWakeService.ACTION_RETRY_BT) },
                    onRequestBtPermission = { cb -> requestBtConnectPermission(cb) },
                    onRequestOverlayPermission = { cb -> requestOverlayPermission(cb) },
                    onPickGoogleServicesJson = { cb ->
                        pendingGoogleServicesCallback = cb
                        googleServicesPicker.launch(arrayOf("application/json", "text/*", "*/*"))
                    },
                    onConfirmBiometricSeal = { draft, onDone, onError ->
                        sealPasswordKeyWithBiometrics(draft, onDone, onError)
                    }
                )
            }
        }
    }

    private fun requestBtConnectPermission(callback: (Boolean) -> Unit) {
        if (BluetoothUnlockServer.hasConnectPermission(this)) {
            callback(true)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            pendingBtPermissionCallback = callback
            btPermLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            callback(true)
        }
    }

    private fun requestOverlayPermission(callback: (Boolean) -> Unit) {
        if (Settings.canDrawOverlays(this)) {
            callback(true)
            return
        }
        pendingOverlayPermissionCallback = callback
        val overlayIntent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        try {
            overlayPermLauncher.launch(overlayIntent)
        } catch (_: Exception) {
            try {
                overlayPermLauncher.launch(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Exception) {
                pendingOverlayPermissionCallback = null
                callback(false)
            }
        }
    }

    private fun syncBackgroundService() {
        val cfg = store.loadConfig()
        val intent = Intent(this, RelayWakeService::class.java).apply {
            action = RelayWakeService.ACTION_SYNC
        }
        if (cfg.serviceEnabled || cfg.btFallbackEnabled) {
            try {
                ContextCompat.startForegroundService(this, intent)
            } catch (e: Exception) {
                EventLogStore.log("SVC", "Failed starting service from UI: ${e.javaClass.simpleName}: ${e.message}")
            }
        } else {
            stopService(Intent(this, RelayWakeService::class.java))
        }
    }

    private fun sendServiceAction(action: String) {
        val intent = Intent(this, RelayWakeService::class.java).apply { this.action = action }
        if (action == RelayWakeService.ACTION_STOP) {
            stopService(Intent(this, RelayWakeService::class.java))
        } else {
            try {
                ContextCompat.startForegroundService(this, intent)
            } catch (e: Exception) {
                EventLogStore.log("SVC", "Failed sending $action to service: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun sealPasswordKeyWithBiometrics(
        draft: PairingDraft,
        onDone: () -> Unit,
        onError: (String) -> Unit
    ) {
        val canAuth = BiometricManager.from(this)
            .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
            onError(getString(R.string.biometric_required))
            return
        }

        val cipher = try {
            vault.createBiometricSealCipher(draft.deviceId)
        } catch (e: Exception) {
            onError(e.message ?: getString(R.string.biometric_keystore_failed))
            return
        }

        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val authedCipher = result.cryptoObject?.cipher
                    if (authedCipher == null) {
                        onError(getString(R.string.biometric_missing_cipher))
                        return
                    }
                    try {
                        val sealedPwKey = vault.finishBiometricSeal(authedCipher, draft.passwordKey)
                        store.savePairedPc(
                            deviceId = draft.deviceId,
                            pcName = draft.pcName,
                            pcOS = draft.pcOS,
                            userName = draft.userName,
                            cloudToken = draft.cloudToken,
                            encryptionKey = draft.encryptionKey,
                            sealedPwKey = sealedPwKey
                        )
                        EventLogStore.log("PAIR", "Paired ${draft.pcName} (${draft.userName})")
                        onDone()
                    } catch (e: Exception) {
                        onError(e.message ?: getString(R.string.biometric_seal_failed))
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onError(getString(R.string.biometric_setup_canceled, errString))
                }
            }
        )

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(getString(R.string.biometric_lock_title, draft.pcName))
            .setSubtitle(getString(R.string.biometric_lock_subtitle))
            .setNegativeButtonText(getString(R.string.action_cancel))
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .build()

        prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
    }
}

private const val TAB_HOME = 0
private const val TAB_SETTINGS = 1
private const val TAB_LOGS = 2

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(
    store: DeviceStore,
    relayClient: RelaySessionClient,
    initialFcmSupported: Boolean,
    onSyncService: () -> Unit,
    onReconnectService: () -> Unit,
    onPingWs: () -> Unit,
    onRetryBt: () -> Unit,
    onRequestBtPermission: ((Boolean) -> Unit) -> Unit,
    onRequestOverlayPermission: ((Boolean) -> Unit) -> Unit,
    onPickGoogleServicesJson: ((String?) -> Unit) -> Unit,
    onConfirmBiometricSeal: (PairingDraft, () -> Unit, (String) -> Unit) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    var selectedTab by rememberSaveable { mutableIntStateOf(TAB_HOME) }
    var showInfo by rememberSaveable { mutableStateOf(false) }
    var fcmSupported by remember { mutableStateOf(initialFcmSupported) }

    BackHandler(enabled = showInfo) {
        showInfo = false
    }

    val initialCfg = remember { store.loadConfig() }
    var vpsUrl by remember { mutableStateOf(initialCfg.vpsUrl) }
    var adminSecret by remember { mutableStateOf(initialCfg.adminSecret) }
    var hideVpsUrl by remember { mutableStateOf(initialCfg.hideVpsUrl) }
    var deviceName by remember { mutableStateOf(initialCfg.deviceName) }
    val defaultDeviceName = remember { store.getDefaultDeviceName() }
    var secretVisible by remember { mutableStateOf(false) }
    var wsEnabled by remember { mutableStateOf(initialCfg.serviceEnabled) }
    var wsWifiOnly by remember { mutableStateOf(initialCfg.wsWifiOnly) }
    var btEnabled by remember { mutableStateOf(initialCfg.btFallbackEnabled) }
    var fcmEnabled by remember { mutableStateOf(initialCfg.fcmEnabled) }
    var hasOverlayPerm by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var instantPopupUnlocked by remember { mutableStateOf(initialCfg.instantPopupUnlocked) }
    var autoBiometricLocked by remember { mutableStateOf(initialCfg.autoBiometricLocked) }
    var promptPosition by remember { mutableStateOf(initialCfg.promptPosition) }
    var pairedPcs by remember { mutableStateOf(store.getPairedPcs()) }
    var showPairDialog by remember { mutableStateOf(false) }
    var pairingBusy by remember { mutableStateOf(false) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasOverlayPerm = Settings.canDrawOverlays(context)
                val cfg = store.loadConfig()
                val needsSvc = cfg.serviceEnabled || cfg.btFallbackEnabled
                val btAdapterOn = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager)
                    ?.adapter?.isEnabled == true
                val curBtStatus = BluetoothUnlockServer.btStatus.value
                val btStale = cfg.btFallbackEnabled && (
                    curBtStatus == "Off" ||
                        (btAdapterOn && curBtStatus.startsWith("Waiting"))
                    )
                if (needsSvc && (!RelayWakeService.isRunning.value || btStale)) {
                    EventLogStore.log(
                        "SVC",
                        "Resyncing service on UI resume (running=${RelayWakeService.isRunning.value}, ws=${cfg.serviceEnabled}, bt=${cfg.btFallbackEnabled}, btOn=$btAdapterOn, btStatus=$curBtStatus)"
                    )
                    onSyncService()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val connStatus by RelayWakeService.status.collectAsState()
    val connDetail by RelayWakeService.statusDetail.collectAsState()
    val directRelayActive by RelayWakeService.directRelayActive.collectAsState()
    val wsPingMs by RelayWakeService.lastWsPingMs.collectAsState()
    val btDetail by BluetoothUnlockServer.btStatus.collectAsState()
    val fcmDetail by FcmRegistrar.fcmStatus.collectAsState()
    val lastUnlockPerf by UnlockPromptLauncher.lastUnlockPerf.collectAsState()
    val logEntries by EventLogStore.entries.collectAsState()

    var httpPingMs by remember { mutableStateOf<Long?>(null) }
    var pingBusy by remember { mutableStateOf(false) }

    fun triggerPing() {
        if (vpsUrl.isBlank() || adminSecret.isBlank()) return
        if (wsEnabled && connStatus == ConnectionStatus.CONNECTED) {
            onPingWs()
        } else {
            scope.launch {
                pingBusy = true
                val res = relayClient.pingRelay(vpsUrl, adminSecret)
                pingBusy = false
                httpPingMs = res.getOrNull()
            }
        }
    }

    LaunchedEffect(Unit) {
        if (fcmEnabled && fcmSupported && vpsUrl.isNotBlank() && adminSecret.isNotBlank()) {
            FcmRegistrar.syncRegistration(context, store, relayClient)
        }
        if (vpsUrl.isNotBlank() && adminSecret.isBlank().not() && !(wsEnabled && connStatus == ConnectionStatus.CONNECTED)) {
            val res = relayClient.pingRelay(vpsUrl, adminSecret)
            httpPingMs = res.getOrNull()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        when {
                            showInfo -> stringResource(R.string.title_info)
                            selectedTab == TAB_SETTINGS -> stringResource(R.string.title_settings)
                            selectedTab == TAB_LOGS -> stringResource(R.string.title_event_logs)
                            else -> stringResource(R.string.app_name)
                        }
                    )
                },
                navigationIcon = {
                    if (showInfo) {
                        IconButton(onClick = { showInfo = false }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.action_back)
                            )
                        }
                    }
                },
                actions = {
                    if (!showInfo && selectedTab == TAB_LOGS) {
                        IconButton(onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("BlowUnlock Logs", EventLogStore.dumpText()))
                            scope.launch { snackbar.showSnackbar(context.getString(R.string.msg_logs_copied)) }
                        }) {
                            Icon(
                                Icons.Filled.ContentCopy,
                                contentDescription = stringResource(R.string.action_copy_logs)
                            )
                        }
                        IconButton(onClick = {
                            EventLogStore.clear()
                            scope.launch { snackbar.showSnackbar(context.getString(R.string.msg_logs_cleared)) }
                        }) {
                            Icon(
                                Icons.Filled.DeleteSweep,
                                contentDescription = stringResource(R.string.action_clear_logs)
                            )
                        }
                    }
                    if (!showInfo) {
                        IconButton(onClick = { showInfo = true }) {
                            Icon(
                                imageVector = Icons.Outlined.Info,
                                contentDescription = stringResource(R.string.action_info)
                            )
                        }
                    }
                }
            )
        },
        bottomBar = {
            if (!showInfo) {
                NavigationBar {
                    NavigationBarItem(
                        selected = selectedTab == TAB_HOME,
                        onClick = { selectedTab = TAB_HOME },
                        icon = { Icon(Icons.Filled.Home, contentDescription = stringResource(R.string.tab_home)) },
                        label = { Text(stringResource(R.string.tab_home)) }
                    )
                    NavigationBarItem(
                        selected = selectedTab == TAB_SETTINGS,
                        onClick = { selectedTab = TAB_SETTINGS },
                        icon = { Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.tab_settings)) },
                        label = { Text(stringResource(R.string.tab_settings)) }
                    )
                    NavigationBarItem(
                        selected = selectedTab == TAB_LOGS,
                        onClick = { selectedTab = TAB_LOGS },
                        icon = { Icon(Icons.AutoMirrored.Filled.ReceiptLong, contentDescription = stringResource(R.string.tab_logs)) },
                        label = { Text(stringResource(R.string.tab_logs_count, logEntries.size)) }
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            if (!showInfo && selectedTab == TAB_HOME) {
                ExtendedFloatingActionButton(
                    onClick = {
                        if (vpsUrl.isBlank() || adminSecret.isBlank()) {
                            selectedTab = TAB_SETTINGS
                            scope.launch { snackbar.showSnackbar(context.getString(R.string.msg_enter_vps_first)) }
                        } else {
                            showPairDialog = true
                        }
                    },
                    icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                    text = { Text(stringResource(R.string.action_pair_pc)) }
                )
            }
        }
    ) { innerPadding ->
        if (showInfo) {
            InfoScreenContent(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                onShowMessage = { msg -> scope.launch { snackbar.showSnackbar(msg) } }
            )
        } else if (selectedTab == TAB_SETTINGS) {
            SettingsTabContent(
                vpsUrl = vpsUrl,
                adminSecret = adminSecret,
                secretVisible = secretVisible,
                fcmSupported = fcmSupported,
                fcmEnabled = fcmEnabled,
                fcmDetail = fcmDetail,
                wsEnabled = wsEnabled,
                wsWifiOnly = wsWifiOnly,
                connDetail = connDetail,
                btEnabled = btEnabled,
                btDetail = btDetail,
                instantPopupUnlocked = instantPopupUnlocked,
                hasOverlayPerm = hasOverlayPerm,
                autoBiometricLocked = autoBiometricLocked,
                promptPosition = promptPosition,
                hideVpsUrl = hideVpsUrl,
                deviceName = deviceName,
                defaultDeviceName = defaultDeviceName,
                onVpsUrlChange = { vpsUrl = it },
                onAdminSecretChange = { adminSecret = it },
                onToggleSecretVisible = { secretVisible = !secretVisible },
                onSaveVpsConfig = {
                    val trimmedUrl = vpsUrl.trim().trimEnd('/')
                    if (!trimmedUrl.startsWith("https://") && !trimmedUrl.startsWith("http://")) {
                        scope.launch { snackbar.showSnackbar(context.getString(R.string.msg_url_must_start_https)) }
                    } else {
                        store.saveConfig(trimmedUrl, adminSecret)
                        vpsUrl = trimmedUrl
                        if (wsEnabled && connStatus != ConnectionStatus.STOPPED) {
                            onReconnectService()
                        }
                        scope.launch {
                            if (fcmEnabled && fcmSupported) {
                                FcmRegistrar.syncRegistration(context, store, relayClient)
                            }
                            httpPingMs = relayClient.pingRelay(trimmedUrl, adminSecret).getOrNull()
                            snackbar.showSnackbar(context.getString(R.string.msg_vps_saved))
                        }
                    }
                },
                onToggleFcm = { enable ->
                    if (enable && (vpsUrl.isBlank() || adminSecret.isBlank())) {
                        scope.launch { snackbar.showSnackbar(context.getString(R.string.msg_save_vps_first)) }
                    } else {
                        if (enable) store.saveConfig(vpsUrl, adminSecret)
                        fcmEnabled = enable
                        store.setFcmEnabled(enable)
                        scope.launch {
                            if (enable) {
                                val res = FcmRegistrar.syncRegistration(context, store, relayClient)
                                if (res.isFailure) {
                                    snackbar.showSnackbar(
                                        res.exceptionOrNull()?.message ?: context.getString(R.string.msg_fcm_register_failed)
                                    )
                                } else {
                                    snackbar.showSnackbar(context.getString(R.string.msg_fcm_wake_ready))
                                }
                            } else {
                                FcmRegistrar.unregister(context, store, relayClient)
                            }
                        }
                    }
                },
                onSyncFcm = {
                    scope.launch {
                        val res = FcmRegistrar.syncRegistration(context, store, relayClient)
                        snackbar.showSnackbar(
                            if (res.isSuccess) context.getString(R.string.msg_fcm_registered)
                            else (res.exceptionOrNull()?.message ?: context.getString(R.string.msg_fcm_sync_failed))
                        )
                    }
                },
                onImportGoogleServices = {
                    onPickGoogleServicesJson { rawJson ->
                        if (rawJson.isNullOrBlank()) return@onPickGoogleServicesJson
                        val imported = FcmRegistrar.importGoogleServicesJson(context, store, rawJson)
                        if (imported.isSuccess) {
                            fcmSupported = FcmRegistrar.isAvailable(context)
                            scope.launch {
                                if (fcmEnabled && vpsUrl.isNotBlank() && adminSecret.isNotBlank()) {
                                    FcmRegistrar.syncRegistration(context, store, relayClient)
                                }
                                snackbar.showSnackbar(
                                    context.getString(R.string.msg_firebase_imported, imported.getOrNull().orEmpty())
                                )
                            }
                        } else {
                            scope.launch {
                                snackbar.showSnackbar(
                                    imported.exceptionOrNull()?.message ?: context.getString(R.string.msg_invalid_google_services)
                                )
                            }
                        }
                    }
                },
                onToggleWs = { enable ->
                    if (enable && (vpsUrl.isBlank() || adminSecret.isBlank())) {
                        scope.launch { snackbar.showSnackbar(context.getString(R.string.msg_save_vps_first)) }
                    } else {
                        if (enable) store.saveConfig(vpsUrl, adminSecret)
                        wsEnabled = enable
                        store.setServiceEnabled(enable)
                        onSyncService()
                    }
                },
                onToggleWsWifiOnly = { wifiOnly ->
                    wsWifiOnly = wifiOnly
                    store.setWsWifiOnlyEnabled(wifiOnly)
                    onSyncService()
                },
                onToggleBt = { enable ->
                    if (!enable) {
                        btEnabled = false
                        store.setBtFallbackEnabled(false)
                        onSyncService()
                    } else {
                        onRequestBtPermission { granted ->
                            if (granted) {
                                btEnabled = true
                                store.setBtFallbackEnabled(true)
                                onSyncService()
                            } else {
                                scope.launch {
                                    snackbar.showSnackbar(context.getString(R.string.msg_bt_permission_required))
                                }
                            }
                        }
                    }
                },
                onRetryBt = {
                    onRequestBtPermission { granted ->
                        if (granted) {
                            onRetryBt()
                            scope.launch { snackbar.showSnackbar(context.getString(R.string.msg_bt_restarting)) }
                        } else {
                            scope.launch { snackbar.showSnackbar(context.getString(R.string.msg_bt_permission_required)) }
                        }
                    }
                },
                onDeviceNameChange = { deviceName = it },
                onSaveDeviceName = {
                    val trimmed = deviceName.trim().take(64)
                    deviceName = trimmed
                    store.setDeviceName(trimmed)
                    scope.launch {
                        snackbar.showSnackbar(
                            context.getString(
                                if (trimmed.isEmpty()) R.string.msg_device_name_reset
                                else R.string.msg_device_name_saved
                            )
                        )
                    }
                },
                onToggleInstantPopupUnlocked = { enable ->
                    if (!enable) {
                        instantPopupUnlocked = false
                        store.setInstantPopupUnlockedEnabled(false)
                    } else {
                        onRequestOverlayPermission { granted ->
                            hasOverlayPerm = granted
                            if (granted) {
                                instantPopupUnlocked = true
                                store.setInstantPopupUnlockedEnabled(true)
                            } else {
                                instantPopupUnlocked = false
                                store.setInstantPopupUnlockedEnabled(false)
                                scope.launch {
                                    snackbar.showSnackbar(
                                        context.getString(R.string.msg_overlay_permission_required)
                                    )
                                }
                            }
                        }
                    }
                },
                onToggleAutoBiometricLocked = { enable ->
                    autoBiometricLocked = enable
                    store.setAutoBiometricLockedEnabled(enable)
                },
                onSelectPromptPosition = { pos ->
                    promptPosition = pos
                    store.setPromptPosition(pos)
                },
                onToggleHideVpsUrl = { hide ->
                    hideVpsUrl = hide
                    store.setHideVpsUrlEnabled(hide)
                },
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            )
        } else if (selectedTab == TAB_LOGS) {
            LogsTabContent(
                entries = logEntries,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            )
        } else {
            val vpsConfigured = vpsUrl.isNotBlank() && adminSecret.isNotBlank()
            val wsConnected = wsEnabled && connStatus == ConnectionStatus.CONNECTED
            val fcmReady = fcmEnabled && fcmSupported && fcmDetail.startsWith("Ready")
            val btListening = btEnabled && btDetail.startsWith("Listening")
            val anyReady = wsConnected || fcmReady || btListening
            val isConnecting = wsEnabled && connStatus == ConnectionStatus.CONNECTING

            val relayHostDisplay = when {
                !vpsConfigured -> stringResource(R.string.home_relay_not_set)
                hideVpsUrl -> stringResource(R.string.home_relay_hidden)
                else -> extractSafeHost(vpsUrl).ifBlank { stringResource(R.string.home_relay_not_set) }
            }

            val pingDisplay = when {
                !vpsConfigured -> "—"
                wsConnected && wsPingMs != null ->
                    if (directRelayActive) "${wsPingMs} ms • WS Direct" else "${wsPingMs} ms • WS"
                pingBusy -> stringResource(R.string.home_ping_measuring)
                httpPingMs != null -> "${httpPingMs} ms • HTTPS"
                else -> "—"
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                if (pairingBusy) {
                    item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
                }

                item {
                    ElevatedCard(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.elevatedCardColors(
                            containerColor = when {
                                anyReady -> MaterialTheme.colorScheme.primaryContainer
                                isConnecting -> MaterialTheme.colorScheme.secondaryContainer
                                else -> MaterialTheme.colorScheme.surfaceVariant
                            }
                        )
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        imageVector = when {
                                            anyReady -> Icons.Filled.CheckCircle
                                            isConnecting -> Icons.Filled.Sync
                                            !vpsConfigured -> Icons.Filled.Warning
                                            else -> Icons.Filled.CloudOff
                                        },
                                        contentDescription = null,
                                        modifier = Modifier.size(30.dp)
                                    )
                                    Column {
                                        Text(
                                            text = when {
                                                anyReady -> stringResource(R.string.home_status_ready)
                                                isConnecting -> stringResource(R.string.home_status_connecting)
                                                !vpsConfigured -> stringResource(R.string.home_status_unconfigured)
                                                else -> stringResource(R.string.home_status_idle)
                                            },
                                            style = MaterialTheme.typography.titleLarge,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Text(
                                            text = when {
                                                wsConnected && directRelayActive -> stringResource(R.string.home_subtitle_ws_direct)
                                                wsConnected -> stringResource(R.string.home_subtitle_ws)
                                                fcmReady -> stringResource(R.string.home_subtitle_fcm)
                                                btListening -> stringResource(R.string.home_subtitle_bt)
                                                !vpsConfigured -> stringResource(R.string.home_subtitle_setup)
                                                else -> stringResource(R.string.home_subtitle_idle)
                                            },
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                }
                                if (vpsConfigured) {
                                    IconButton(onClick = { triggerPing() }) {
                                        Icon(
                                            Icons.Filled.Refresh,
                                            contentDescription = stringResource(R.string.action_ping_relay)
                                        )
                                    }
                                }
                            }

                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.14f)
                            )

                            HomeMetricRow(
                                label = stringResource(R.string.home_label_relay),
                                value = relayHostDisplay
                            )
                            HomeMetricRow(
                                label = stringResource(R.string.home_label_ping),
                                value = pingDisplay
                            )
                            if (lastUnlockPerf != null) {
                                HomeMetricRow(
                                    label = stringResource(R.string.home_label_last_unlock),
                                    value = lastUnlockPerf!!
                                )
                            }

                            if (!vpsConfigured || (!wsEnabled && !fcmEnabled && !btEnabled)) {
                                OutlinedButton(
                                    onClick = { selectedTab = TAB_SETTINGS },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(stringResource(R.string.action_open_settings))
                                }
                            }
                        }
                    }
                }

                item {
                    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.home_channels_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            HomeChannelStatusRow(
                                name = stringResource(R.string.ws_title),
                                status = when {
                                    !wsEnabled -> stringResource(R.string.status_off)
                                    wsConnected && directRelayActive -> "$connDetail • Direct"
                                    else -> connDetail
                                },
                                active = wsConnected,
                                warning = wsEnabled && !wsConnected
                            )
                            HorizontalDivider()
                            HomeChannelStatusRow(
                                name = stringResource(R.string.fcm_title_short),
                                status = when {
                                    !fcmEnabled -> stringResource(R.string.status_off)
                                    !fcmSupported -> stringResource(R.string.fcm_subtitle_missing)
                                    else -> fcmDetail
                                },
                                active = fcmReady,
                                warning = fcmEnabled && !fcmReady
                            )
                            HorizontalDivider()
                            HomeChannelStatusRow(
                                name = stringResource(R.string.bt_title_short),
                                status = if (btEnabled) btDetail else stringResource(R.string.status_off),
                                active = btListening,
                                warning = btEnabled && !btListening
                            )
                        }
                    }
                }

                item {
                    Text(
                        text = stringResource(R.string.paired_pcs_title, pairedPcs.size),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }

                if (pairedPcs.isEmpty()) {
                    item {
                        OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = stringResource(R.string.paired_pcs_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(16.dp)
                            )
                        }
                    }
                } else {
                    items(pairedPcs, key = { it.deviceId }) { pc ->
                        PairedPcCard(
                            pc = pc,
                            onRemove = {
                                val removed = store.removePairedPc(pc.deviceId)
                                pairedPcs = store.getPairedPcs()
                                if (removed != null) {
                                    EventLogStore.log("PAIR", "Unpaired ${removed.pcName}")
                                    scope.launch {
                                        relayClient.revokeCloudToken(vpsUrl, adminSecret, removed.cloudToken)
                                        snackbar.showSnackbar(context.getString(R.string.msg_unpaired, removed.pcName))
                                    }
                                }
                            }
                        )
                    }
                }

                item { Spacer(Modifier.height(72.dp)) }
            }
        }
    }

    if (showPairDialog) {
        PairPcDialog(
            onDismiss = { showPairDialog = false },
            onPayloadCaptured = { raw ->
                showPairDialog = false
                store.saveConfig(vpsUrl, adminSecret)
                pairingBusy = true
                scope.launch {
                    try {
                        val qr = relayClient.parsePairingInput(raw)
                        val cfg = store.loadConfig()
                        val draft = relayClient.performCloudPairing(
                            vpsUrl = cfg.vpsUrl,
                            adminSecret = cfg.adminSecret,
                            phoneId = cfg.phoneId,
                            qr = qr,
                            deviceName = store.getEffectiveDeviceName()
                        )
                        pairingBusy = false
                        onConfirmBiometricSeal(
                            draft,
                            {
                                pairedPcs = store.getPairedPcs()
                                if (!wsEnabled && !fcmEnabled) {
                                    wsEnabled = true
                                    store.setServiceEnabled(true)
                                    onSyncService()
                                }
                                scope.launch {
                                    snackbar.showSnackbar(context.getString(R.string.msg_paired, draft.pcName, draft.userName))
                                }
                            },
                            { err ->
                                scope.launch {
                                    relayClient.revokeCloudToken(cfg.vpsUrl, cfg.adminSecret, draft.cloudToken)
                                    snackbar.showSnackbar(err)
                                }
                            }
                        )
                    } catch (e: Exception) {
                        pairingBusy = false
                        EventLogStore.log("PAIR", "Pairing error: ${e.message ?: e.javaClass.simpleName}")
                        snackbar.showSnackbar(e.message ?: context.getString(R.string.msg_pairing_failed))
                    }
                }
            }
        )
    }
}

private fun extractSafeHost(vpsUrl: String): String {
    val trimmed = vpsUrl.trim()
    if (trimmed.isBlank()) return ""
    return runCatching { Uri.parse(trimmed).host.orEmpty() }.getOrDefault("")
}

@Composable
private fun HomeMetricRow(
    label: String,
    value: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun HomeChannelStatusRow(
    name: String,
    status: String,
    active: Boolean,
    warning: Boolean
) {
    val dotColor = when {
        active -> Color(0xFF2E7D32)
        warning -> Color(0xFFED6C02)
        else -> MaterialTheme.colorScheme.outline
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = status,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun SettingsTabContent(
    vpsUrl: String,
    adminSecret: String,
    secretVisible: Boolean,
    fcmSupported: Boolean,
    fcmEnabled: Boolean,
    fcmDetail: String,
    wsEnabled: Boolean,
    wsWifiOnly: Boolean,
    connDetail: String,
    btEnabled: Boolean,
    btDetail: String,
    instantPopupUnlocked: Boolean,
    hasOverlayPerm: Boolean,
    autoBiometricLocked: Boolean,
    promptPosition: PromptPosition,
    hideVpsUrl: Boolean,
    deviceName: String,
    defaultDeviceName: String,
    onVpsUrlChange: (String) -> Unit,
    onAdminSecretChange: (String) -> Unit,
    onToggleSecretVisible: () -> Unit,
    onSaveVpsConfig: () -> Unit,
    onToggleFcm: (Boolean) -> Unit,
    onSyncFcm: () -> Unit,
    onImportGoogleServices: () -> Unit,
    onToggleWs: (Boolean) -> Unit,
    onToggleWsWifiOnly: (Boolean) -> Unit,
    onToggleBt: (Boolean) -> Unit,
    onRetryBt: () -> Unit,
    onDeviceNameChange: (String) -> Unit,
    onSaveDeviceName: () -> Unit,
    onToggleInstantPopupUnlocked: (Boolean) -> Unit,
    onToggleAutoBiometricLocked: (Boolean) -> Unit,
    onSelectPromptPosition: (PromptPosition) -> Unit,
    onToggleHideVpsUrl: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = stringResource(R.string.settings_transports_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.fcm_title),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = if (!fcmSupported) {
                                    stringResource(R.string.fcm_subtitle_missing)
                                } else if (fcmEnabled) {
                                    fcmDetail
                                } else {
                                    stringResource(R.string.fcm_subtitle_off)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (fcmSupported && fcmEnabled) {
                                IconButton(onClick = onSyncFcm) {
                                    Icon(
                                        Icons.Filled.Refresh,
                                        contentDescription = stringResource(R.string.action_reregister_fcm)
                                    )
                                }
                            }
                            Switch(
                                checked = fcmEnabled,
                                enabled = fcmSupported,
                                onCheckedChange = onToggleFcm
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = onImportGoogleServices,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Filled.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.size(8.dp))
                        Text(
                            stringResource(
                                if (fcmSupported) R.string.fcm_replace_json else R.string.fcm_import_json
                            )
                        )
                    }

                    HorizontalDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.ws_title),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = if (wsEnabled) connDetail else stringResource(R.string.status_off),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = wsEnabled,
                            onCheckedChange = onToggleWs
                        )
                    }

                    if (wsEnabled) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.ws_wifi_only_title),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = stringResource(
                                        if (wsWifiOnly) R.string.ws_wifi_only_on else R.string.ws_wifi_only_off
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = wsWifiOnly,
                                onCheckedChange = onToggleWsWifiOnly
                            )
                        }
                    }

                    HorizontalDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    Icons.Filled.Bluetooth,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = stringResource(R.string.bt_title),
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                            Text(
                                text = if (btEnabled) btDetail else stringResource(R.string.bt_subtitle_off),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (btEnabled) {
                                IconButton(onClick = onRetryBt) {
                                    Icon(
                                        Icons.Filled.Refresh,
                                        contentDescription = stringResource(R.string.action_retry_bt)
                                    )
                                }
                            }
                            Switch(
                                checked = btEnabled,
                                onCheckedChange = onToggleBt
                            )
                        }
                    }
                }
            }
        }

        item {
            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = stringResource(R.string.vps_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    OutlinedTextField(
                        value = vpsUrl,
                        onValueChange = onVpsUrlChange,
                        label = { Text(stringResource(R.string.vps_url_label)) },
                        placeholder = { Text(stringResource(R.string.vps_url_placeholder)) },
                        singleLine = true,
                        visualTransformation = if (hideVpsUrl) {
                            PasswordVisualTransformation()
                        } else {
                            VisualTransformation.None
                        },
                        trailingIcon = {
                            IconButton(onClick = { onToggleHideVpsUrl(!hideVpsUrl) }) {
                                Icon(
                                    imageVector = if (hideVpsUrl) Icons.Filled.Visibility else Icons.Filled.VisibilityOff,
                                    contentDescription = stringResource(R.string.action_toggle_vps_url)
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = adminSecret,
                        onValueChange = onAdminSecretChange,
                        label = { Text(stringResource(R.string.vps_secret_label)) },
                        singleLine = true,
                        visualTransformation = if (secretVisible) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = onToggleSecretVisible) {
                                Icon(
                                    imageVector = if (secretVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                    contentDescription = stringResource(R.string.action_toggle_secret)
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = onSaveVpsConfig,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.action_save))
                    }
                }
            }
        }

        item {
            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = stringResource(R.string.prompt_settings_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.prompt_instant_unlocked_title),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = stringResource(
                                    if (instantPopupUnlocked && hasOverlayPerm) {
                                        R.string.prompt_instant_unlocked_on
                                    } else {
                                        R.string.prompt_instant_unlocked_off
                                    }
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = instantPopupUnlocked && hasOverlayPerm,
                            onCheckedChange = onToggleInstantPopupUnlocked
                        )
                    }

                    HorizontalDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.prompt_auto_bio_locked_title),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = stringResource(
                                    if (autoBiometricLocked) {
                                        R.string.prompt_auto_bio_locked_on
                                    } else {
                                        R.string.prompt_auto_bio_locked_off
                                    }
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = autoBiometricLocked,
                            onCheckedChange = onToggleAutoBiometricLocked
                        )
                    }
                }
            }
        }

        item {
            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = stringResource(R.string.prompt_position_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = stringResource(R.string.prompt_position_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val options = listOf(
                        PromptPosition.TOP to stringResource(R.string.prompt_position_top),
                        PromptPosition.CENTER to stringResource(R.string.prompt_position_center),
                        PromptPosition.BOTTOM to stringResource(R.string.prompt_position_bottom)
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        options.forEachIndexed { index, (pos, label) ->
                            SegmentedButton(
                                selected = promptPosition == pos,
                                onClick = { onSelectPromptPosition(pos) },
                                shape = SegmentedButtonDefaults.itemShape(
                                    index = index,
                                    count = options.size
                                )
                            ) {
                                Text(label)
                            }
                        }
                    }
                }
            }
        }

        item {
            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = stringResource(R.string.privacy_settings_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.settings_hide_vps_url_title),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = stringResource(
                                    if (hideVpsUrl) {
                                        R.string.settings_hide_vps_url_on
                                    } else {
                                        R.string.settings_hide_vps_url_off
                                    }
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = hideVpsUrl,
                            onCheckedChange = onToggleHideVpsUrl
                        )
                    }
                }
            }
        }

        item {
            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = stringResource(R.string.device_identity_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    OutlinedTextField(
                        value = deviceName,
                        onValueChange = { onDeviceNameChange(it.take(64)) },
                        label = { Text(stringResource(R.string.settings_device_name_label)) },
                        placeholder = { Text(defaultDeviceName) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = stringResource(R.string.settings_device_name_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = onSaveDeviceName,
                        modifier = Modifier.align(Alignment.End)
                    ) {
                        Text(stringResource(R.string.action_save))
                    }
                }
            }
        }
    }
}

@Composable
private fun LogsTabContent(
    entries: List<String>,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    LaunchedEffect(entries.size) {
        if (entries.isNotEmpty()) {
            listState.animateScrollToItem(entries.size - 1)
        }
    }
    if (entries.isEmpty()) {
        Column(
            modifier = modifier.padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = stringResource(R.string.logs_empty),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    } else {
        LazyColumn(
            state = listState,
            modifier = modifier,
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            items(entries) { line ->
                Text(
                    text = line,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
private fun PairedPcCard(
    pc: PairedPc,
    onRemove: () -> Unit
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Computer,
                contentDescription = null,
                modifier = Modifier.size(32.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = pc.pcName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "${pc.userName} • ${pc.pcOS}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                AssistChip(
                    onClick = {},
                    enabled = false,
                    label = { Text(stringResource(R.string.chip_hardware_biometric_key)) }
                )
            }
            IconButton(onClick = onRemove) {
                Icon(
                    imageVector = Icons.Filled.Delete,
                    contentDescription = stringResource(R.string.action_unpair_pc),
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}
