package com.ragbaz.bridge

import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Versioned authenticated encryption; the Android caller supplies a non-exportable Keystore key. */
object CredentialCrypto {
    fun seal(key: SecretKey, clear: ByteArray, associatedData: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(associatedData)
        check(cipher.iv.size == 12)
        return byteArrayOf(1) + cipher.iv + cipher.doFinal(clear)
    }
    fun open(key: SecretKey, sealed: ByteArray, associatedData: ByteArray): ByteArray {
        require(sealed.size >= 29 && sealed[0] == 1.toByte()) { "invalid encrypted credential" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed.copyOfRange(1, 13)))
        cipher.updateAAD(associatedData)
        return cipher.doFinal(sealed, 13, sealed.size - 13)
    }
}
