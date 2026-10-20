package com.ragbaz.bridge

import org.junit.Assert.*
import org.junit.Test
import javax.crypto.KeyGenerator

class CredentialsTest {
    private fun key() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val aad = "https://falcon.ragbaz.cc\u0000falcon".toByteArray()

    @Test fun normalizesHostAndDefaultPort() {
        assertEquals("https://falcon.ragbaz.cc", ServiceEndpoint.normalize("falcon.ragbaz.cc"))
        assertEquals("https://falcon.ragbaz.cc", ServiceEndpoint.normalize("https://FALCON.ragbaz.cc:443/"))
    }
    @Test fun refusesUnsafeOrigins() {
        listOf("http://falcon.ragbaz.cc", "https://user:key@falcon.ragbaz.cc", "https://falcon.ragbaz.cc/api/v0/",
            "https://falcon.ragbaz.cc?key=x", "https://falcon.ragbaz.cc#fragment", "https://falcon.ragbaz.cc:444",
            " falcon.ragbaz.cc", "https://falcon.ragbaz.cc/../", "https://bad_host.example", "https://falcon.ragbaz.cc\\evil")
            .forEach { raw ->
                try { ServiceEndpoint.normalize(raw); fail("origin accepted") }
                catch (_: IllegalArgumentException) { /* expected; never include secret-bearing input in output */ }
            }
    }
    @Test fun validatesKeysWithoutHeaderInjection() {
        ServiceEndpoint.validateKey("synthetic-key-for-tests")
        listOf("", "with space", "header\r\ninjection", "x".repeat(4097)).forEach {
            try { ServiceEndpoint.validateKey(it); fail("key accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }
    @Test fun validatesServiceTypes() {
        ServiceEndpoint.validateType("falcon")
        try { ServiceEndpoint.validateType("../code"); fail("type accepted") }
        catch (_: IllegalArgumentException) { }
    }
    @Test fun authenticatedEncryptionRoundTrip() {
        val master = key(); val raw = "synthetic-test-credential".toByteArray()
        val sealed = CredentialCrypto.seal(master, raw, aad)
        assertArrayEquals(raw, CredentialCrypto.open(master, sealed, aad))
        assertFalse(sealed.toString(Charsets.ISO_8859_1).contains(raw.toString(Charsets.UTF_8)))
    }
    @Test fun newNonceForEveryWrite() {
        val master = key(); val raw = "synthetic-test-credential".toByteArray()
        assertFalse(CredentialCrypto.seal(master, raw, aad).contentEquals(CredentialCrypto.seal(master, raw, aad)))
    }
    @Test fun refusesTamperingWrongKeyAndOriginSwap() {
        val master = key(); val sealed = CredentialCrypto.seal(master, "test".toByteArray(), aad)
        val damaged = sealed.clone().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        for ((k, data, binding) in listOf(Triple(master, damaged, aad), Triple(key(), sealed, aad),
                Triple(master, sealed, "https://other.example\u0000falcon".toByteArray()))) {
            try { CredentialCrypto.open(k, data, binding); fail("invalid encrypted credential accepted") }
            catch (_: java.security.GeneralSecurityException) { }
        }
    }
}
