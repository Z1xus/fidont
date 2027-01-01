package us.z1x.fidont.ctap2

import us.z1x.fidont.store.Credential

class AttestedKey(
    val publicKey: ByteArray,
    val certificateChain: List<ByteArray>,
)

interface KeyStore {
    // Only implementations that can attest a freshly generated signing key opt in.
    fun generateAttested(
        id: ByteArray,
        clientDataHash: ByteArray,
    ): AttestedKey? = null

    fun generate(id: ByteArray): ByteArray?

    suspend fun sign(
        credential: Credential,
        data: ByteArray,
        registering: Boolean,
    ): ByteArray?

    fun hmac(
        id: ByteArray,
        salt: ByteArray,
    ): ByteArray?

    fun publicKey(id: ByteArray): ByteArray?

    suspend fun verify(): Boolean

    fun delete(id: ByteArray)
}
