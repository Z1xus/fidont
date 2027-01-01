package us.z1x.fidont.ui

import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import us.z1x.fidont.R
import us.z1x.fidont.store.Credential
import java.security.Signature
import javax.crypto.Cipher

private sealed class Request {
    val result = CompletableDeferred<Any?>()

    class Authenticate(
        val title: String,
        val subtitle: String?,
        val crypto: BiometricPrompt.CryptoObject,
    ) : Request()

    class Choose(
        val credentials: List<Credential>,
    ) : Request()

    class Attest(
        val rpId: String,
        val caller: String,
    ) : Request()
}

class PromptActivity : ComponentActivity() {
    private val cancellation = CancellationSignal()
    private var shown: Request? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val request = request ?: return finish()
        shown = request
        request.result.invokeOnCompletion { runOnUiThread(::finish) }
        when (request) {
            is Request.Authenticate -> authenticate(request)
            is Request.Choose -> setContent { AppTheme { Chooser(request) } }
            is Request.Attest -> setContent { AppTheme { Attestation(request) } }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cancellation.cancel()
        shown?.result?.complete(null)
    }

    private fun authenticate(request: Request.Authenticate) {
        val callback =
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    request.result.complete(result.cryptoObject)
                }

                override fun onAuthenticationError(
                    errorCode: Int,
                    errString: CharSequence,
                ) {
                    request.result.complete(null)
                }
            }
        BiometricPrompt
            .Builder(this)
            .setTitle(request.title)
            .apply { request.subtitle?.let(::setSubtitle) }
            .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
            .build()
            .authenticate(request.crypto, cancellation, mainExecutor, callback)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Chooser(request: Request.Choose) {
        ModalBottomSheet(onDismissRequest = { request.result.complete(null) }) {
            Text(
                stringResource(R.string.prompt_choose),
                Modifier.padding(horizontal = 24.dp),
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                request.credentials.first().rpId,
                Modifier.padding(start = 24.dp, end = 24.dp, bottom = 16.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyLarge,
            )
            request.credentials.forEach { credential ->
                ListItem(
                    headlineContent = { Text(credential.userName) },
                    supportingContent = credential.displayName.takeIf { it.isNotEmpty() }?.let { { Text(it) } },
                    leadingContent = { Avatar(credential.userName) },
                    modifier = Modifier.clickable { request.result.complete(credential) }.padding(horizontal = 8.dp),
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
            }
        }
    }

    // dismissing cancels the registration, skipping continues it with self attestation
    @Composable
    private fun Attestation(request: Request.Attest) {
        AlertDialog(
            onDismissRequest = { request.result.complete(null) },
            title = { Text(stringResource(R.string.attestation_title)) },
            text = {
                Text(
                    stringResource(R.string.attestation_message, request.rpId, request.caller),
                    Modifier.verticalScroll(rememberScrollState()),
                )
            },
            dismissButton = {
                TextButton(onClick = { request.result.complete(false) }) { Text(stringResource(R.string.attestation_skip)) }
            },
            confirmButton = {
                TextButton(onClick = { request.result.complete(true) }) { Text(stringResource(R.string.attestation_share)) }
            },
        )
    }

    companion object {
        private val mutex = Mutex()
        private var request: Request? = null

        suspend fun authenticate(
            context: Context,
            credential: Credential,
            registering: Boolean,
            signature: Signature,
        ): Signature? {
            val title = context.getString(if (registering) R.string.prompt_create else R.string.prompt_sign_in, credential.rpId)
            return unlock(context, Request.Authenticate(title, credential.userName, BiometricPrompt.CryptoObject(signature)))?.signature
        }

        suspend fun unlock(
            context: Context,
            title: Int,
            cipher: Cipher,
        ): Cipher? = unlock(context, Request.Authenticate(context.getString(title), null, BiometricPrompt.CryptoObject(cipher)))?.cipher

        private suspend fun unlock(
            context: Context,
            request: Request.Authenticate,
        ) = show(context, request) as BiometricPrompt.CryptoObject?

        suspend fun choose(
            context: Context,
            credentials: List<Credential>,
        ): Credential? = show(context, Request.Choose(credentials)) as Credential?

        suspend fun confirmAttestation(
            context: Context,
            rpId: String,
            caller: String,
        ): Boolean? = show(context, Request.Attest(rpId, caller)) as Boolean?

        private suspend fun show(
            context: Context,
            request: Request,
        ): Any? =
            mutex.withLock {
                this.request = request
                context.startActivity(Intent(context, PromptActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                try {
                    request.result.await()
                } finally {
                    request.result.cancel()
                    this.request = null
                }
            }
    }
}
