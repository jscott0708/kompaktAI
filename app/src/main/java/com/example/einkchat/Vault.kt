package com.example.einkchat

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.RandomAccessFile
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Everything the app remembers (answer log, lessons, style model) is stored encrypted: AES-256-GCM with a key that lives in the
 * Android Keystore and never leaves it. If encryption is unavailable nothing is written (learning becomes memory-only) rather than
 * falling back to plain text. Deleting the key (/wipe) makes any leftover copy permanently unreadable.
 */
object Vault {
    private const val ALIAS = "einkchat_vault"
    @Volatile var healthy = true

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore"); ks.load(null)
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return g.generateKey()
    }

    /** Returns false (and writes nothing) if encryption fails. */
    fun write(f: File, text: String): Boolean = try {
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key())
        val out = byteArrayOf(1) + c.iv + c.doFinal(text.toByteArray(Charsets.UTF_8))   // [version][12-byte IV][ciphertext+tag]
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp"); tmp.writeBytes(out)
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        true
    } catch (_: Throwable) { healthy = false; false }

    /** Null if missing or unreadable (wrong key, damaged). */
    fun read(f: File): String? = try {
        if (!f.exists()) null else {
            val b = f.readBytes()
            if (b.size < 14 || b[0] != 1.toByte()) null else {
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 1, 12))
                String(c.doFinal(b, 13, b.size - 13), Charsets.UTF_8)
            }
        }
    } catch (_: Throwable) { null }

    fun selfTest(probe: File): Boolean {
        healthy = write(probe, "ok") && read(probe) == "ok"
        probe.delete()
        return healthy
    }

    /** Overwrite with zeros, then delete. (Flash storage can keep stale blocks, which is why the key is destroyed too.) */
    fun shred(f: File) {
        try {
            if (f.exists() && f.isFile) RandomAccessFile(f, "rw").use { r ->
                val z = ByteArray(8192); var left = r.length(); r.seek(0)
                while (left > 0) { val n = minOf(left, z.size.toLong()).toInt(); r.write(z, 0, n); left -= n }
                r.fd.sync()
            }
        } catch (_: Throwable) {}
        f.delete()
    }

    fun destroyKey() {
        try { val ks = KeyStore.getInstance("AndroidKeyStore"); ks.load(null); ks.deleteEntry(ALIAS) } catch (_: Throwable) {}
    }
}
