package us.z1x.fidont.transport.provider

import android.content.Intent
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.GetCredentialResponse
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialUnknownException
import androidx.credentials.exceptions.GetCredentialUnknownException
import androidx.credentials.provider.CallingAppInfo
import androidx.credentials.provider.PendingIntentHandler
import androidx.credentials.provider.ProviderCreateCredentialRequest
import androidx.credentials.provider.ProviderGetCredentialRequest
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import us.z1x.fidont.BuildConfig
import us.z1x.fidont.R
import us.z1x.fidont.app
import us.z1x.fidont.ctap2.CtapException
import us.z1x.fidont.ctap2.ES256
import us.z1x.fidont.ctap2.UNSUPPORTED_ALGORITHM
import us.z1x.fidont.keystore.AttestationUnavailable
import us.z1x.fidont.sha256
import us.z1x.fidont.ui.PromptActivity
import java.security.GeneralSecurityException
import java.security.ProviderException

private const val CREATE = "webauthn.create"
private const val GET = "webauthn.get"
private val TRANSPORTS = JSONArray(listOf("internal", "hybrid", "usb", "nfc"))
private val PRF_CONTEXT = "WebAuthn PRF".toByteArray() + 0

// X.509 header of a P-256 public key, the uncompressed point follows
private val SPKI_HEADER = "3059301306072a8648ce3d020106082a8648ce3d030107034200".hexToByteArray()

class ProviderActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.Default) { respond() }
            setResult(if (result == null) RESULT_CANCELED else RESULT_OK, result)
            finish()
        }
    }

    private suspend fun respond(): Intent? {
        val create = PendingIntentHandler.retrieveProviderCreateCredentialRequest(intent)
        val get = PendingIntentHandler.retrieveProviderGetCredentialRequest(intent)
        val result = Intent()
        try {
            when {
                create != null -> PendingIntentHandler.setCreateCredentialResponse(result, create(create) ?: return null)
                get != null -> PendingIntentHandler.setGetCredentialResponse(result, get(get))
                else -> return null
            }
        } catch (error: AttestationUnavailable) {
            return keyError(create != null, R.string.attestation_failed, error)
        } catch (error: GeneralSecurityException) {
            return keyError(create != null, R.string.key_operation_failed, error)
        } catch (error: ProviderException) {
            return keyError(create != null, R.string.key_operation_failed, error)
        } catch (_: CtapException) {
            return null
        } catch (_: JSONException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: IllegalStateException) {
            // the caller claims a web origin but is not a trusted browser
            return null
        }
        return result
    }

    // the caller may not show the error, so tell the user as well
    private suspend fun keyError(
        creating: Boolean,
        message: Int,
        error: Exception,
    ): Intent {
        Log.w("FidontProvider", "Keystore operation failed", error)
        val result = Intent()
        val text = getString(message)
        withContext(Dispatchers.Main) { Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show() }
        if (creating) {
            PendingIntentHandler.setCreateCredentialException(result, CreateCredentialUnknownException(text))
        } else {
            PendingIntentHandler.setGetCredentialException(result, GetCredentialUnknownException(text))
        }
        return result
    }

    private suspend fun create(request: ProviderCreateCredentialRequest): CreatePublicKeyCredentialResponse? {
        val call = request.callingRequest as CreatePublicKeyCredentialRequest
        val options = JSONObject(call.requestJson)
        val user = options.getJSONObject("user")
        val excluded = options.optJSONArray("excludeCredentials") ?: JSONArray()
        val exclude = (0 until excluded.length()).map { decode(excluded.getJSONObject(it).getString("id")) }
        val algorithms = options.getJSONArray("pubKeyCredParams")
        if ((0 until algorithms.length()).none { algorithms.getJSONObject(it).getLong("alg") == ES256 }) {
            throw CtapException(UNSUPPORTED_ALGORITHM)
        }
        val (clientData, clientDataHash) =
            clientData(CREATE, options.getString("challenge"), request.callingAppInfo, call.clientDataHash)
        val rpId = options.getJSONObject("rp").getString("id")
        val formats = options.optJSONArray("attestationFormats") ?: JSONArray()
        val preference = options.optString("attestation")
        // do not ask about a registration that fails anyway
        val offer =
            offerAndroidKey(preference, List(formats.length()) { formats.getString(it) }, app.keys.backup) &&
                app.keys.secure &&
                !app.authenticator.excluded(rpId, exclude)
        val attest =
            if (offer) {
                PromptActivity.confirmAttestation(this, rpId, request.callingAppInfo.packageName) ?: return null
            } else {
                false
            }
        if (BuildConfig.DEBUG) {
            Log.i("FidontAttestation", "Registration: direct=${preference == "direct"}, offer=$offer, share=$attest")
        }
        val registration =
            app.authenticator.register(
                clientDataHash = clientDataHash,
                rpId = rpId,
                androidKey = attest,
                userId = decode(user.getString("id")),
                userName = user.getString("name"),
                displayName = user.optString("displayName"),
                discoverable = true,
                exclude = exclude,
            )
        val attestation = encodeAttestation(registration.authData, registration.signature, registration.certificateChain)
        val response =
            JSONObject()
                .put("clientDataJSON", encode(clientData))
                .put("attestationObject", encode(attestation))
                .put("authenticatorData", encode(registration.authData))
                .put("publicKey", encode(SPKI_HEADER + registration.publicKey))
                .put("publicKeyAlgorithm", ES256)
                .put("transports", TRANSPORTS)
        val results = JSONObject().put("credProps", JSONObject().put("rk", true))
        prf(options, registration.credential.id)?.let { results.put("prf", it.put("enabled", true)) }
        return CreatePublicKeyCredentialResponse(credential(registration.credential.id, response, results))
    }

    private suspend fun get(request: ProviderGetCredentialRequest): GetCredentialResponse {
        val option = request.credentialOptions.filterIsInstance<GetPublicKeyCredentialOption>().first()
        val options = JSONObject(option.requestJson)
        val (clientData, clientDataHash) =
            clientData(GET, options.getString("challenge"), request.callingAppInfo, option.clientDataHash)
        val id = intent.getByteArrayExtra(CREDENTIAL_ID)!!
        val assertion = app.authenticator.assert(options.getString("rpId"), clientDataHash, listOf(id))
        val response =
            JSONObject()
                .put("clientDataJSON", encode(clientData))
                .put("authenticatorData", encode(assertion.authData))
                .put("signature", encode(assertion.signature))
                .put("userHandle", encode(assertion.credential.userId))
        val results = JSONObject()
        prf(options, id)?.let { results.put("prf", it) }
        return GetCredentialResponse(PublicKeyCredential(credential(id, response, results)))
    }

    private fun prf(
        options: JSONObject,
        id: ByteArray,
    ): JSONObject? {
        val prf = options.optJSONObject("extensions")?.optJSONObject("prf") ?: return null
        val inputs = prf.optJSONObject("evalByCredential")?.optJSONObject(encode(id)) ?: prf.optJSONObject("eval")
        val results = JSONObject()
        for (name in inputs?.keys() ?: return JSONObject()) {
            val output = app.authenticator.secret(id, sha256(PRF_CONTEXT + decode(inputs.getString(name)))) ?: return JSONObject()
            results.put(name, encode(output))
        }
        return JSONObject().put("results", results)
    }

    private fun credential(
        id: ByteArray,
        response: JSONObject,
        results: JSONObject,
    ): String =
        JSONObject()
            .put("id", encode(id))
            .put("rawId", encode(id))
            .put("type", "public-key")
            .put("authenticatorAttachment", "platform")
            .put("response", response)
            .put("clientExtensionResults", results)
            .toString()

    private fun clientData(
        type: String,
        challenge: String,
        caller: CallingAppInfo,
        browserHash: ByteArray?,
    ): Pair<ByteArray, ByteArray> {
        val data = JSONObject().put("type", type).put("challenge", challenge)
        val browser = caller.isOriginPopulated()
        if (browser) {
            data.put("origin", caller.getOrigin(assets.open("browsers.json").bufferedReader().use { it.readText() }))
        } else {
            val certificate = caller.signingInfo.apkContentsSigners[0].toByteArray()
            data.put("origin", "android:apk-key-hash:" + encode(sha256(certificate)))
            data.put("androidPackageName", caller.packageName)
        }
        val json = data.toString().toByteArray()
        // only a trusted browser may supply its own client data
        return json to (browserHash?.takeIf { browser } ?: sha256(json))
    }

    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    private fun decode(text: String) = Base64.decode(text, Base64.URL_SAFE)
}
