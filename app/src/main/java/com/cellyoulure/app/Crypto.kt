package com.cellyoulure.app

import android.util.Base64
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Every connection-setup message between two linked phones is sealed with AES-256-GCM using the
 * key the pair agreed on at pairing time. The relay (Supabase Realtime or the local network) only
 * ever sees ciphertext, and a message that was tampered with or sent by an unpaired device fails to open.
 */
object Crypto {
    private val rnd = SecureRandom()

    fun newKey(): String = b64(ByteArray(32).also { rnd.nextBytes(it) })

    fun seal(keyB64: String, plain: String, aad: String): Pair<String, String> {
        val iv = ByteArray(12).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(unb64(keyB64), "AES"), GCMParameterSpec(128, iv))
        c.updateAAD(aad.toByteArray())
        return b64(iv) to b64(c.doFinal(plain.toByteArray()))
    }

    fun open(keyB64: String, ivB64: String, ctB64: String, aad: String): String? = try {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(unb64(keyB64), "AES"), GCMParameterSpec(128, unb64(ivB64)))
        c.updateAAD(aad.toByteArray())
        String(c.doFinal(unb64(ctB64)))
    } catch (e: Exception) {
        null
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)
}
