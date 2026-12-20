package dev.blowunlock.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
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
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.core.content.ContextCompat
import dev.blowunlock.app.data.DeviceStore
import dev.blowunlock.app.data.EventLogStore
import dev.blowunlock.app.data.PairedPc
import dev.blowunlock.app.network.BluetoothUnlockServer
import dev.blowunlock.app.network.PairingDraft
import dev.blowunlock.app.network.RelaySessionClient
import dev.blowunlock.app.security.SecureKeyVault
import dev.blowunlock.app.service.ConnectionStatus
import dev.blowunlock.app.service.FcmRegistrar
import dev.blowunlock.app.service.RelayWakeService
import dev.blowunlock.app.ui.theme.BlowUnlockTheme
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val vault = SecureKeyVault()
    private lateinit var store: DeviceStore
    private val relayClient = RelaySessionClient()
    private var pendingBtPermissionCallback: ((Boolean) -> Unit)? = null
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
                    onRequestBtPermission = { cb -> requestBtConnectPermission(cb) },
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

    private fun syncBackgroundService() {
        val cfg = store.loadConfig()
        val intent = Intent(this, RelayWakeService::class.java).apply {
            action = RelayWakeService.ACTION_SYNC
        }
        if (cfg.serviceEnabled || cfg.btFallbackEnabled) {
            ContextCompat.startForegroundService(this, intent)
        } else {
            startService(intent)
        }
    }

    private fun sendServiceAction(action: String) {
        val intent = Intent(this, RelayWakeService::class.java).apply { this.action = action }
        if (action == RelayWakeService.ACTION_STOP) {
            startService(intent)
        } else {
            ContextCompat.startForegroundService(this, intent)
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
            onError("Strong biometric authentication is required on this device")
            return
        }

        val cipher = try {
            vault.createBiometricSealCipher(draft.deviceId)
        } catch (e: Exception) {
            onError(e.message ?: "Failed to initialize Android KeyStore")
            return
        }

        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val authedCipher = result.cryptoObject?.cipher
                    if (authedCipher == null) {
                        onError("Missing authenticated cipher")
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
                        onError(e.message ?: "Failed sealing secret key")
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onError("Biometric setup canceled: $errString")
                }
            }
        )

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Lock key for ${draft.pcName}")
            .setSubtitle("Verify biometric to bind this PC's secret to hardware")
            .setNegativeButtonText("Cancel")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .build()

        prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(
    store: DeviceStore,
    relayClient: RelaySessionClient,
    initialFcmSupported: Boolean,
    onSyncService: () -> Unit,
    onReconnectService: () -> Unit,
    onRequestBtPermission: ((Boolean) -> Unit) -> Unit,
    onPickGoogleServicesJson: ((String?) -> Unit) -> Unit,
    onConfirmBiometricSeal: (PairingDraft, () -> Unit, (String) -> Unit) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    var selectedTab by remember { mutableIntStateOf(0) }
    var fcmSupported by remember { mutableStateOf(initialFcmSupported) }

    val initialCfg = remember { store.loadConfig() }
    var vpsUrl by remember { mutableStateOf(initialCfg.vpsUrl) }
    var adminSecret by remember { mutableStateOf(initialCfg.adminSecret) }
    var secretVisible by remember { mutableStateOf(false) }
    var wsEnabled by remember { mutableStateOf(initialCfg.serviceEnabled) }
    var btEnabled by remember { mutableStateOf(initialCfg.btFallbackEnabled) }
    var fcmEnabled by remember { mutableStateOf(initialCfg.fcmEnabled) }
    var pairedPcs by remember { mutableStateOf(store.getPairedPcs()) }
    var showPairDialog by remember { mutableStateOf(false) }
    var pairingBusy by remember { mutableStateOf(false) }

    val connStatus by RelayWakeService.status.collectAsState()
    val connDetail by RelayWakeService.statusDetail.collectAsState()
    val btDetail by BluetoothUnlockServer.btStatus.collectAsState()
    val fcmDetail by FcmRegistrar.fcmStatus.collectAsState()
    val logEntries by EventLogStore.entries.collectAsState()

    LaunchedEffect(Unit) {
        if (fcmEnabled && fcmSupported && vpsUrl.isNotBlank() && adminSecret.isNotBlank()) {
            FcmRegistrar.syncRegistration(context, store, relayClient)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (selectedTab == 0) "BlowUnlock" else "Event Logs") },
                actions = {
                    if (selectedTab == 1) {
                        IconButton(onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("BlowUnlock Logs", EventLogStore.dumpText()))
                            scope.launch { snackbar.showSnackbar("Logs copied to clipboard") }
                        }) {
                            Icon(Icons.Filled.ContentCopy, contentDescription = "Copy logs")
                        }
                        IconButton(onClick = {
                            EventLogStore.clear()
                            scope.launch { snackbar.showSnackbar("Logs cleared") }
                        }) {
                            Icon(Icons.Filled.DeleteSweep, contentDescription = "Clear logs")
                        }
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Filled.Home, contentDescription = "Home") },
                    label = { Text("Home") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Filled.ReceiptLong, contentDescription = "Logs") },
                    label = { Text("Logs (${logEntries.size})") }
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            if (selectedTab == 0) {
                ExtendedFloatingActionButton(
                    onClick = {
                        if (vpsUrl.isBlank() || adminSecret.isBlank()) {
                            scope.launch { snackbar.showSnackbar("Enter and save your VPS URL & secret first") }
                        } else {
                            showPairDialog = true
                        }
                    },
                    icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                    text = { Text("Pair PC") }
                )
            }
        }
    ) { innerPadding ->
        if (selectedTab == 1) {
            LogsTabContent(
                entries = logEntries,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            )
        } else {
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
                            containerColor = MaterialTheme.colorScheme.secondaryContainer
                        )
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "FCM Push Wake (Low Battery)",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                    Text(
                                        text = if (!fcmSupported) {
                                            "Import your google-services.json below to enable"
                                        } else if (fcmEnabled) {
                                            fcmDetail
                                        } else {
                                            "Off — enable to wake without persistent 4G socket"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (fcmSupported && fcmEnabled) {
                                        IconButton(onClick = {
                                            scope.launch {
                                                val res = FcmRegistrar.syncRegistration(context, store, relayClient)
                                                snackbar.showSnackbar(
                                                    if (res.isSuccess) "FCM token registered"
                                                    else (res.exceptionOrNull()?.message ?: "FCM sync failed")
                                                )
                                            }
                                        }) {
                                            Icon(
                                                Icons.Filled.Refresh,
                                                contentDescription = "Re-register FCM",
                                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                                            )
                                        }
                                    }
                                    Switch(
                                        checked = fcmEnabled,
                                        enabled = fcmSupported,
                                        onCheckedChange = { enable ->
                                            if (enable && (vpsUrl.isBlank() || adminSecret.isBlank())) {
                                                scope.launch { snackbar.showSnackbar("Save your VPS URL and secret first") }
                                                return@Switch
                                            }
                                            if (enable) store.saveConfig(vpsUrl, adminSecret)
                                            fcmEnabled = enable
                                            store.setFcmEnabled(enable)
                                            scope.launch {
                                                if (enable) {
                                                    val res = FcmRegistrar.syncRegistration(context, store, relayClient)
                                                    if (res.isFailure) {
                                                        snackbar.showSnackbar(res.exceptionOrNull()?.message ?: "FCM register failed")
                                                    } else {
                                                        snackbar.showSnackbar("FCM wake ready — you can turn off Persistent WebSocket")
                                                    }
                                                } else {
                                                    FcmRegistrar.unregister(context, store, relayClient)
                                                }
                                            }
                                        }
                                    )
                                }
                            }

                            OutlinedButton(
                                onClick = {
                                    onPickGoogleServicesJson { rawJson ->
                                        if (rawJson.isNullOrBlank()) return@onPickGoogleServicesJson
                                        val imported = FcmRegistrar.importGoogleServicesJson(context, store, rawJson)
                                        if (imported.isSuccess) {
                                            fcmSupported = FcmRegistrar.isAvailable(context)
                                            scope.launch {
                                                if (fcmEnabled && vpsUrl.isNotBlank() && adminSecret.isNotBlank()) {
                                                    FcmRegistrar.syncRegistration(context, store, relayClient)
                                                }
                                                snackbar.showSnackbar("Imported Firebase config (${imported.getOrNull()})")
                                            }
                                        } else {
                                            scope.launch {
                                                snackbar.showSnackbar(imported.exceptionOrNull()?.message ?: "Invalid google-services.json")
                                            }
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Filled.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.size(8.dp))
                                Text(if (fcmSupported) "Replace google-services.json" else "Import google-services.json")
                            }

                            HorizontalDivider(color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.15f))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Persistent WebSocket",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                    Text(
                                        text = if (wsEnabled) connDetail else "Off",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                }
                                Switch(
                                    checked = wsEnabled,
                                    onCheckedChange = { enable ->
                                        if (enable && (vpsUrl.isBlank() || adminSecret.isBlank())) {
                                            scope.launch { snackbar.showSnackbar("Save your VPS URL and secret first") }
                                        } else {
                                            if (enable) store.saveConfig(vpsUrl, adminSecret)
                                            wsEnabled = enable
                                            store.setServiceEnabled(enable)
                                            onSyncService()
                                        }
                                    }
                                )
                            }

                            HorizontalDivider(color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.15f))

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
                                            modifier = Modifier.size(18.dp),
                                            tint = MaterialTheme.colorScheme.onSecondaryContainer
                                        )
                                        Text(
                                            text = "Bluetooth Fallback (Offline)",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer
                                        )
                                    }
                                    Text(
                                        text = if (btEnabled) btDetail else "Off — passive Secure RFCOMM when BT is on",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                }
                                Switch(
                                    checked = btEnabled,
                                    onCheckedChange = { enable ->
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
                                                        snackbar.showSnackbar("Nearby devices permission is required for Bluetooth fallback")
                                                    }
                                                }
                                            }
                                        }
                                    }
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
                                text = "Self-Hosted VPS",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            OutlinedTextField(
                                value = vpsUrl,
                                onValueChange = { vpsUrl = it },
                                label = { Text("VPS URL") },
                                placeholder = { Text("https://unlock.example.com") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = adminSecret,
                                onValueChange = { adminSecret = it },
                                label = { Text("Relay Admin Secret") },
                                singleLine = true,
                                visualTransformation = if (secretVisible) {
                                    VisualTransformation.None
                                } else {
                                    PasswordVisualTransformation()
                                },
                                trailingIcon = {
                                    IconButton(onClick = { secretVisible = !secretVisible }) {
                                        Icon(
                                            imageVector = if (secretVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                            contentDescription = "Toggle secret visibility"
                                        )
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Button(
                                onClick = {
                                    val trimmedUrl = vpsUrl.trim().trimEnd('/')
                                    if (!trimmedUrl.startsWith("https://") && !trimmedUrl.startsWith("http://")) {
                                        scope.launch { snackbar.showSnackbar("URL must start with https://") }
                                        return@Button
                                    }
                                    store.saveConfig(trimmedUrl, adminSecret)
                                    vpsUrl = trimmedUrl
                                    if (wsEnabled && connStatus != ConnectionStatus.STOPPED) {
                                        onReconnectService()
                                    }
                                    scope.launch {
                                        if (fcmEnabled && fcmSupported) {
                                            FcmRegistrar.syncRegistration(context, store, relayClient)
                                        }
                                        snackbar.showSnackbar("VPS configuration saved")
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Save")
                            }
                        }
                    }
                }

                item {
                    Text(
                        text = "Paired Computers (${pairedPcs.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }

                if (pairedPcs.isEmpty()) {
                    item {
                        OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = "No paired computers yet. Tap Pair PC to scan a PulseUnlock Cloud QR code.",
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
                                        snackbar.showSnackbar("Unpaired ${removed.pcName}")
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
                            qr = qr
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
                                scope.launch { snackbar.showSnackbar("Paired ${draft.pcName} (${draft.userName})") }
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
                        snackbar.showSnackbar(e.message ?: "Pairing failed")
                    }
                }
            }
        )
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
                text = "No events logged yet.",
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
                    label = { Text("Hardware biometric key") }
                )
            }
            IconButton(onClick = onRemove) {
                Icon(
                    imageVector = Icons.Filled.Delete,
                    contentDescription = "Unpair PC",
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}
