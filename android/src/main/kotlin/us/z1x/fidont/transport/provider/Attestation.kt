package us.z1x.fidont.transport.provider

import us.z1x.fidont.cbor.Cbor
import us.z1x.fidont.ctap2.ES256

private const val ANDROID_KEY = "android-key"
private const val PACKED = "packed"

internal fun offerAndroidKey(
    preference: String,
    formats: List<String>,
    backup: Boolean,
): Boolean {
    if (backup || preference != "direct") return false
    // Prefer self-attestation when a nonempty list has no supported format.
    return formats.isEmpty() || formats.firstOrNull { it == PACKED || it == ANDROID_KEY } == ANDROID_KEY
}

internal fun encodeAttestation(
    authData: ByteArray,
    signature: ByteArray,
    chain: List<ByteArray>?,
): ByteArray {
    val statement = mutableMapOf<String, Any>("alg" to ES256, "sig" to signature)
    if (chain != null) {
        require(chain.size >= 2 && chain.all { it.isNotEmpty() })
        statement["x5c"] = chain
    }
    return Cbor.encode(
        mapOf(
            "fmt" to if (chain == null) PACKED else ANDROID_KEY,
            "attStmt" to statement,
            "authData" to authData,
        ),
    )
}
