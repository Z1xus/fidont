package us.z1x.fidont.transport.provider

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import us.z1x.fidont.cbor.Cbor
import us.z1x.fidont.ctap2.AttestedKey
import us.z1x.fidont.ctap2.Authenticator
import us.z1x.fidont.ctap2.CtapException
import us.z1x.fidont.ctap2.ES256
import us.z1x.fidont.ctap2.KeyStore
import us.z1x.fidont.store.Credential
import us.z1x.fidont.store.Database
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec

class AttestationTest {
    @Test
    fun sharingRequiresDirectRequestAndNoBackup() {
        assertTrue(offerAndroidKey("direct", emptyList(), false))
        assertTrue(offerAndroidKey("direct", listOf("android-key"), false))
        assertFalse(offerAndroidKey("direct", listOf("packed"), false))
        assertFalse(offerAndroidKey("direct", emptyList(), true))
        for (mode in listOf("", "none", "indirect", "enterprise", "unknown")) {
            assertFalse(offerAndroidKey(mode, emptyList(), false))
        }
    }

    @Test
    fun honorsFirstSupportedFormat() {
        assertFalse(offerAndroidKey("direct", listOf("packed", "android-key"), false))
        assertTrue(offerAndroidKey("direct", listOf("other", "android-key", "packed"), false))
        assertFalse(offerAndroidKey("direct", listOf("other"), false))
    }

    @Test
    fun packedDoesNotDiscloseCertificates() {
        val obj = Cbor.decode(encodeAttestation(byteArrayOf(1), byteArrayOf(2), null)) as Map<*, *>
        assertEquals("packed", obj["fmt"])
        assertFalse((obj["attStmt"] as Map<*, *>).containsKey("x5c"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsIncompleteChain() {
        encodeAttestation(byteArrayOf(1), byteArrayOf(2), listOf(byteArrayOf(3)))
    }

    // Opaque certificate placeholders test transport only. Real hardware trust requires a device and RP.
    private class TestKeys : KeyStore {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val chain = listOf(byteArrayOf(1, 2), byteArrayOf(3, 4))
        var challenge: ByteArray? = null
        var unavailable = false
        var cancel = false
        var failSigning = false
        var deleted = false

        override fun generate(id: ByteArray): ByteArray = error("Unexpected self-attestation fallback")

        override fun generateAttested(
            id: ByteArray,
            clientDataHash: ByteArray,
        ): AttestedKey? {
            challenge = clientDataHash
            return if (unavailable) null else AttestedKey(publicKey(id), chain)
        }

        override fun publicKey(id: ByteArray) =
            pair.public.encoded
                .takeLast(65)
                .toByteArray()

        override fun delete(id: ByteArray) {
            deleted = true
        }

        override suspend fun verify() = true

        override fun hmac(
            id: ByteArray,
            salt: ByteArray,
        ): ByteArray? = null

        override suspend fun sign(
            credential: Credential,
            data: ByteArray,
            registering: Boolean,
        ): ByteArray? =
            when {
                cancel -> null
                failSigning -> throw java.security.SignatureException()
                else ->
                    Signature.getInstance("SHA256withECDSA").run {
                        initSign(pair.private)
                        update(data)
                        sign()
                    }
            }
    }

    private val keys = TestKeys()
    private val hash = MessageDigest.getInstance("SHA-256").digest("clientDataJSON".toByteArray())

    private fun register(data: ByteArray = hash) =
        runBlocking {
            val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
            try {
                Database.Schema.create(driver)
                val auth = Authenticator(keys, Database(driver).credentialQueries) { it.first() }
                auth.register(data, "example.com", byteArrayOf(1), "test", "test", true, emptyList(), androidKey = true)
            } finally {
                driver.close()
            }
        }

    @Test
    fun registrationBindsTheSameHashAndPreservesChainOrder() {
        val reg = register()
        assertArrayEquals(hash, keys.challenge)
        val obj = Cbor.decode(encodeAttestation(reg.authData, reg.signature, reg.certificateChain)) as Map<*, *>
        assertEquals("android-key", obj["fmt"])
        val stmt = obj["attStmt"] as Map<*, *>
        assertEquals(ES256, stmt["alg"])
        val chain = stmt["x5c"] as List<*>
        assertEquals(2, chain.size)
        keys.chain.forEachIndexed { i, cert -> assertArrayEquals(cert, chain[i] as ByteArray) }
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(keys.pair.public)
        verifier.update(obj["authData"] as ByteArray)
        verifier.update(hash)
        assertTrue(verifier.verify(stmt["sig"] as ByteArray))
        verifier.update(reg.authData + ByteArray(32))
        assertFalse(verifier.verify(reg.signature))
    }

    @Test
    fun registrationRefusesAnExcludedCredential() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            Database.Schema.create(driver)
            val auth = Authenticator(keys, Database(driver).credentialQueries) { it.first() }

            fun create(exclude: List<ByteArray>) =
                runBlocking { auth.register(hash, "example.com", byteArrayOf(1), "test", "test", true, exclude, androidKey = true) }

            val id = create(emptyList()).credential.id
            assertTrue(auth.excluded("example.com", listOf(id)))
            assertFalse(auth.excluded("example.org", listOf(id)))
            assertFalse(auth.excluded("example.com", emptyList()))
            keys.challenge = null
            assertThrows(CtapException::class.java) { create(listOf(id)) }
            assertNull(keys.challenge)
        } finally {
            driver.close()
        }
    }

    @Test
    fun rejectsMalformedHashBeforeGeneration() {
        assertThrows(IllegalArgumentException::class.java) { register(ByteArray(31)) }
        assertNull(keys.challenge)
    }

    @Test
    fun unavailableDoesNotDowngrade() {
        keys.unavailable = true
        assertThrows(CtapException::class.java) { register() }
    }

    @Test
    fun signingFailureRemovesNewKey() {
        keys.failSigning = true
        assertThrows(java.security.SignatureException::class.java) { register() }
        assertTrue(keys.deleted)
    }

    @Test
    fun cancellationRemovesNewKey() {
        keys.cancel = true
        assertThrows(CtapException::class.java) { register() }
        assertTrue(keys.deleted)
    }
}
