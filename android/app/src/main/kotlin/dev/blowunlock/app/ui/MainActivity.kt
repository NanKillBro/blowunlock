package dev.blowunlock.app.ui

import android.Manifest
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.blowunlock.app.data.DeviceStore
import dev.blowunlock.app.data.PairedPc
import dev.blowunlock.app.network.PairingDraft
import dev.blowunlock.app.network.RelaySessionClient
import dev.blowunlock.app.security.SecureKeyVault
import dev.blowunlock.app.service.ConnectionStatus
import dev.blowunlock.app.service.RelayWakeService
import dev.blowunlock.app.ui.theme.BlowUnlockTheme
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val vault = SecureKeyVault()
    private lateinit var store: DeviceStore
    private val relayClient = RelaySessionClient()

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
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
                    onToggleService = { enabled ->
                        if (enabled) startWakeService(RelayWakeService.ACTION_START)
                        else startWakeService(RelayWakeService.ACTION_STOP)
                    },
                    onReconnectService = {
                        startWakeService(RelayWakeService.ACTION_RECONNECT)
                    },
                    onConfirmBiometricSeal = { draft, onDone, onError ->
                        sealPasswordKeyWithBiometrics(draft, onDone, onError)
                    }
                )
            }
        }
    }

    private fun startWakeService(action: String) {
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
    onToggleService: (Boolean) -> Unit,
    onReconnectService: () -> Unit,
    onConfirmBiometricSeal: (PairingDraft, () -> Unit, (String) -> Unit) -> Unit
) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    val initialCfg = remember { store.loadConfig() }
    var vpsUrl by remember { mutableStateOf(initialCfg.vpsUrl) }
    var adminSecret by remember { mutableStateOf(initialCfg.adminSecret) }
    var secretVisible by remember { mutableStateOf(false) }
    var pairedPcs by remember { mutableStateOf(store.getPairedPcs()) }
    var showPairDialog by remember { mutableStateOf(false) }
    var pairingBusy by remember { mutableStateOf(false) }

    val connStatus by RelayWakeService.status.collectAsState()
    val connDetail by RelayWakeService.statusDetail.collectAsState()
    val isRunning = connStatus != ConnectionStatus.STOPPED

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("BlowUnlock") })
        },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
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
    ) { innerPadding ->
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
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Background Relay",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Text(
                                text = connDetail,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                        Switch(
                            checked = isRunning,
                            onCheckedChange = { enable ->
                                if (enable && (vpsUrl.isBlank() || adminSecret.isBlank())) {
                                    scope.launch { snackbar.showSnackbar("Save your VPS URL and secret first") }
                                } else {
                                    if (enable) store.saveConfig(vpsUrl, adminSecret)
                                    onToggleService(enable)
                                }
                            }
                        )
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
                                if (isRunning) onReconnectService()
                                scope.launch { snackbar.showSnackbar("VPS configuration saved") }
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
                                if (!isRunning) onToggleService(true)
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
                        snackbar.showSnackbar(e.message ?: "Pairing failed")
                    }
                }
            }
        )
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
