package dev.blowunlock.app.ui

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import dev.blowunlock.app.R
import dev.blowunlock.app.data.DeviceStore
import dev.blowunlock.app.data.EventLogStore
import dev.blowunlock.app.data.PairedPc
import dev.blowunlock.app.data.PromptPosition
import dev.blowunlock.app.network.ActiveUnlockSession
import dev.blowunlock.app.security.SecureKeyVault
import dev.blowunlock.app.service.PendingUnlockRegistry
import dev.blowunlock.app.service.UnlockPromptLauncher
import dev.blowunlock.app.ui.theme.BlowUnlockTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.crypto.Cipher

class UnlockPromptActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_PC_NAME = "pc_name"
        const val EXTRA_PC_OS = "pc_os"
        const val EXTRA_TRANSPORT = "transport"
        const val EXTRA_WAKE_START_ELAPSED_MS = "wake_start_elapsed_ms"
    }

    private data class PromptUiState(
        val pcName: String,
        val pcOS: String,
        val transport: String,
        val user: String,
        val program: String,
        val position: PromptPosition
    )

    private val vault = SecureKeyVault()
    private lateinit var store: DeviceStore
    private var session: ActiveUnlockSession? = null
    private var pairedPc: PairedPc? = null
    private var responded = false
    private var pendingAuthCipher: Cipher? = null
    private var prewarmedCipher: Deferred<Result<Cipher>>? = null
    private var wakeStartElapsedMs = 0L
    private var activityCreatedElapsedMs = 0L
    private var uiState by mutableStateOf<PromptUiState?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        activityCreatedElapsedMs = SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        EventLogStore.init(applicationContext)
        store = DeviceStore(applicationContext, vault)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    rejectAndFinish("CANCEL")
                }
            }
        )

        if (!bindPromptIntent(intent)) {
            closePrompt()
            return
        }

        setContent {
            BlowUnlockTheme {
                val state = uiState
                if (state != null) {
                    UnlockPromptScreen(
                        pcName = state.pcName,
                        pcOS = state.pcOS,
                        transport = state.transport,
                        user = state.user,
                        program = state.program,
                        position = state.position,
                        onApprove = {
                            val prewarmed = prewarmedCipher
                            prewarmedCipher = null
                            triggerBiometric(prewarmed)
                        },
                        onDeny = { rejectAndFinish("CANCEL") }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val prev = session
        if (prev != null) {
            PendingUnlockRegistry.releaseDevice(prev.deviceId)
            if (!responded) {
                CoroutineScope(Dispatchers.IO).launch { runCatching { prev.sendError("CANCEL") } }
            }
        }
        session = null
        pairedPc = null
        responded = false
        pendingAuthCipher = null
        prewarmedCipher = null
        wakeStartElapsedMs = 0L
        activityCreatedElapsedMs = SystemClock.elapsedRealtime()
        if (!bindPromptIntent(intent)) {
            closePrompt()
        }
    }

    private fun bindPromptIntent(launchIntent: Intent): Boolean {
        val sessionId = launchIntent.getStringExtra(EXTRA_SESSION_ID).orEmpty()
        val pcName = launchIntent.getStringExtra(EXTRA_PC_NAME).orEmpty().ifBlank { "PC" }
        val pcOS = launchIntent.getStringExtra(EXTRA_PC_OS).orEmpty()
        val transport = launchIntent.getStringExtra(EXTRA_TRANSPORT).orEmpty().ifBlank { "Cloud" }
        wakeStartElapsedMs = launchIntent.getLongExtra(EXTRA_WAKE_START_ELAPSED_MS, 0L)

        val pending = PendingUnlockRegistry.take(sessionId) ?: return false
        val active = pending.session
        session = active
        pairedPc = store.findByDeviceId(active.deviceId)
        uiState = PromptUiState(
            pcName = pcName,
            pcOS = pcOS,
            transport = transport,
            user = active.user,
            program = active.program,
            position = store.getPromptPosition()
        )

        prewarmedCipher = pending.preparedCipher

        // On lockscreen, respect the user's auto-biometric preference; when unlocked
        // (notification tap or instant unlocked popup), always start biometric immediately.
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!km.isKeyguardLocked || store.isAutoBiometricLockedEnabled()) {
            val prewarmed = prewarmedCipher
            prewarmedCipher = null
            triggerBiometric(prewarmed)
        }
        return true
    }

    private fun closePrompt() {
        finishAndRemoveTask()
    }

    override fun onResumeFragments() {
        super.onResumeFragments()
        maybeLaunchPendingBiometric()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            UnlockPromptLauncher.releasePromptHandoffWakeLock()
            maybeLaunchPendingBiometric()
        }
    }

    private fun maybeLaunchPendingBiometric() {
        if (!hasWindowFocus()) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (supportFragmentManager.isStateSaved) return
        if (isFinishing || isDestroyed || responded) return
        val cipher = pendingAuthCipher ?: return
        pendingAuthCipher = null
        launchBiometricPrompt(cipher)
    }

    override fun onDestroy() {
        super.onDestroy()
        UnlockPromptLauncher.releasePromptHandoffWakeLock()
        val active = session
        if (active != null) {
            PendingUnlockRegistry.releaseDevice(active.deviceId)
        }
        if (!responded) {
            active?.let { s ->
                EventLogStore.log("UNLOCK", "Dismissed (${s.transportName}) -> CANCEL")
                CoroutineScope(Dispatchers.IO).launch { runCatching { s.sendError("CANCEL") } }
            }
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(UnlockPromptLauncher.NOTIF_PROMPT_ID)
    }

    private fun triggerBiometric(preparedCipher: Deferred<Result<Cipher>>? = null) {
        val active = session ?: return
        val pc = pairedPc ?: store.findByDeviceId(active.deviceId).also { pairedPc = it }
        if (pc == null) {
            rejectAndFinish("NOT_PAIRED")
            return
        }

        lifecycleScope.launch {
            val canAuth = withContext(Dispatchers.IO) {
                BiometricManager.from(this@UnlockPromptActivity)
                    .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            }
            if (isFinishing || isDestroyed || responded) return@launch
            if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
                Toast.makeText(
                    this@UnlockPromptActivity,
                    getString(R.string.prompt_biometric_unavailable),
                    Toast.LENGTH_LONG
                ).show()
                rejectAndFinish("APP_ERROR")
                return@launch
            }

            val cipherResult = preparedCipher?.await() ?: withContext(Dispatchers.IO) {
                runCatching { vault.createBiometricUnsealCipher(pc.deviceId, pc.pwKeyIv) }
            }
            if (isFinishing || isDestroyed || responded) return@launch

            val cipher = cipherResult.getOrElse { e ->
                Toast.makeText(
                    this@UnlockPromptActivity,
                    e.message ?: getString(R.string.prompt_key_invalidated),
                    Toast.LENGTH_LONG
                ).show()
                rejectAndFinish("NOT_PAIRED")
                return@launch
            }

            pendingAuthCipher = cipher
            maybeLaunchPendingBiometric()
        }
    }

    private fun launchBiometricPrompt(cipher: Cipher) {
        val active = session ?: return
        val pc = pairedPc ?: store.findByDeviceId(active.deviceId).also { pairedPc = it }
        if (pc == null) {
            rejectAndFinish("NOT_PAIRED")
            return
        }

        val nowElapsed = SystemClock.elapsedRealtime()
        val actDelta = nowElapsed - activityCreatedElapsedMs
        val wakeInfo = if (wakeStartElapsedMs > 0L) {
            val wakeDelta = nowElapsed - wakeStartElapsedMs
            UnlockPromptLauncher.recordUnlockPerf("${wakeDelta} ms (${active.transportName})")
            "wake->bio=${wakeDelta}ms, "
        } else {
            UnlockPromptLauncher.recordUnlockPerf("${actDelta} ms (${active.transportName})")
            ""
        }
        EventLogStore.log("PERF", "Biometric requested (${active.transportName}): ${wakeInfo}activity->bio=${actDelta}ms")

        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val authedCipher = result.cryptoObject?.cipher
                    if (authedCipher == null) {
                        rejectAndFinish("APP_ERROR")
                        return
                    }
                    responded = true
                    CoroutineScope(Dispatchers.IO).launch {
                        try {
                            val pwKey = vault.finishBiometricUnseal(authedCipher, pc.pwKeyCt)
                            active.sendApproval(pwKey)
                            EventLogStore.log("UNLOCK", "Approved ${pc.pcName} via ${active.transportName}")
                        } catch (e: Exception) {
                            EventLogStore.log("UNLOCK", "Unseal/send error: ${e.message ?: e.javaClass.simpleName}")
                            runCatching { active.sendError("APP_ERROR") }
                        }
                        runOnUiThread { closePrompt() }
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                        errorCode == BiometricPrompt.ERROR_USER_CANCELED
                    ) {
                        rejectAndFinish("CANCEL")
                    }
                }
            }
        )

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(getString(R.string.prompt_biometric_title, pc.pcName))
            .setSubtitle("${active.user} • ${active.program}")
            .setNegativeButtonText(getString(R.string.action_deny))
            .setConfirmationRequired(false)
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .build()

        prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
    }

    private fun rejectAndFinish(code: String) {
        if (responded) return
        responded = true
        val active = session
        if (active != null) {
            EventLogStore.log("UNLOCK", "Rejected (${active.transportName}) -> $code")
        }
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { active?.sendError(code) }
            runOnUiThread { closePrompt() }
        }
    }
}

@Composable
private fun UnlockPromptScreen(
    pcName: String,
    pcOS: String,
    transport: String,
    user: String,
    program: String,
    position: PromptPosition,
    onApprove: () -> Unit,
    onDeny: () -> Unit
) {
    val alignment = when (position) {
        PromptPosition.TOP -> Alignment.TopCenter
        PromptPosition.CENTER -> Alignment.Center
        PromptPosition.BOTTOM -> Alignment.BottomCenter
    }
    val topPadding = if (position == PromptPosition.TOP) 88.dp else 20.dp
    val bottomPadding = if (position == PromptPosition.BOTTOM) 24.dp else 20.dp

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color.Transparent
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, top = topPadding, bottom = bottomPadding),
            contentAlignment = alignment
        ) {
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Fingerprint,
                            contentDescription = null,
                            modifier = Modifier.size(32.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.prompt_title, pcName),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = listOf(pcOS, stringResource(R.string.prompt_via, transport))
                                    .filter { it.isNotBlank() }
                                    .joinToString(" • "),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.prompt_user, user),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Text(
                                text = program,
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 140.dp)
                                    .verticalScroll(rememberScrollState())
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedButton(
                            onClick = onDeny,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Filled.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(6.dp))
                            Text(stringResource(R.string.action_deny))
                        }
                        Button(
                            onClick = onApprove,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Filled.Fingerprint, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(6.dp))
                            Text(stringResource(R.string.action_verify))
                        }
                    }
                }
            }
        }
    }
}
