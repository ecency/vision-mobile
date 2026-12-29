package com.ecency.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.ProviderException
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import javax.crypto.KeyGenerator
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey

/**
 * Stands for the "AndroidKeyStore" provider, which Robolectric does not have (the real one: `KeystoreSecureStoreTest`,
 * instrumented). It answers as the framework does on Android 7 to 11, where the key service is a process of its own: a
 * keystore object keeps the connection it was loaded with. One whose service went away reads as "no such key" (null,
 * nothing thrown), one that was loaded while there was no service throws at every question, both also once the service is
 * back (seen on Android 11). Making a key throws while there is none.
 */
internal object FakeAndroidKeyStore {
    val keys: MutableMap<String, SecretKey> = Collections.synchronizedMap(linkedMapOf())

    /** The key service cannot be reached at all. */
    @Volatile var away = false

    /** Questions about keys go unanswered while making one works (the service comes and goes). */
    @Volatile var readsUnanswered = false

    /** What reading an existing key throws, by alias (a key that is there and does not work). */
    val broken: MutableMap<String, () -> Exception> = Collections.synchronizedMap(linkedMapOf())

    /** Every alias a key was made for, in order. */
    val made: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Volatile private var generation = 0

    /** The key service restarted: its keys are all there, connections made before stay dead. */
    fun restartService() {
        generation++
    }

    fun install() {
        remove()
        Security.addProvider(FakeProvider())
    }

    fun remove() {
        Security.removeProvider(NAME)
        keys.clear()
        broken.clear()
        made.clear()
        away = false
        readsUnanswered = false
        generation = 0
    }

    private const val NAME = "AndroidKeyStore"

    private class FakeProvider : Provider(NAME, 1.0, "test double") {
        init {
            put("KeyStore.$NAME", KeyStoreDouble::class.java.name)
            put("KeyGenerator.AES", KeyGeneratorDouble::class.java.name)
        }
    }

    class KeyStoreDouble : KeyStoreSpi() {
        private var connection: Int? = null
        private val connected: Boolean
            get() = (connection ?: throw NullPointerException("no service")) == generation && !away && !readsUnanswered

        override fun engineLoad(stream: InputStream?, password: CharArray?) {
            connection = generation.takeUnless { away }
        }

        override fun engineGetKey(alias: String, password: CharArray?): Key? {
            if (!connected) return null
            val key = keys[alias] ?: return null
            broken[alias]?.let { throw it() }
            return key
        }

        override fun engineContainsAlias(alias: String) = connected && alias in keys
        override fun engineIsKeyEntry(alias: String) = engineContainsAlias(alias)

        override fun engineDeleteEntry(alias: String) {
            if (!connected) return
            keys.remove(alias)
            broken.remove(alias)
        }

        override fun engineAliases(): Enumeration<String> = Collections.enumeration(if (connected) keys.keys.toList() else emptyList())
        override fun engineSize() = if (connected) keys.size else 0
        override fun engineGetCertificateChain(alias: String): Array<Certificate>? = null
        override fun engineGetCertificate(alias: String): Certificate? = null
        override fun engineGetCreationDate(alias: String): Date? = null
        override fun engineIsCertificateEntry(alias: String) = false
        override fun engineGetCertificateAlias(cert: Certificate): String? = null
        override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray?, chain: Array<out Certificate>?) = throw UnsupportedOperationException()
        override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<out Certificate>?) = throw UnsupportedOperationException()
        override fun engineSetCertificateEntry(alias: String, cert: Certificate) = throw UnsupportedOperationException()
        override fun engineStore(stream: OutputStream?, password: CharArray?) = throw UnsupportedOperationException()
    }

    class KeyGeneratorDouble : KeyGeneratorSpi() {
        private lateinit var alias: String

        override fun engineInit(params: AlgorithmParameterSpec, random: SecureRandom?) {
            alias = (params as KeyGenParameterSpec).keystoreAlias
        }

        override fun engineInit(random: SecureRandom?) = throw UnsupportedOperationException()
        override fun engineInit(keysize: Int, random: SecureRandom?) = throw UnsupportedOperationException()

        override fun engineGenerateKey(): SecretKey {
            if (away) throw ProviderException("Keystore operation failed")
            // a new key takes the place of the one its alias had, a broken one too
            broken.remove(alias)
            return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { keys[alias] = it; made += alias }
        }
    }
}

/** The disk takes no write of a preferences file meanwhile: their folder gives way to a file, then comes back as it was. */
internal fun <T> withoutWrites(context: Context, block: () -> T): T {
    val folder = File(context.dataDir, "shared_prefs")
    val away = File(folder.parentFile, "shared_prefs.away")
    check(folder.renameTo(away) && folder.createNewFile())
    try {
        return block()
    } finally {
        check(folder.delete() && away.renameTo(folder))
    }
}

/** What the end of the process does to the preferences: the next one to ask for a file reads it from the disk again. */
internal fun forgetLoadedPreferences() =
    ReflectionHelpers.setStaticField(Class.forName("android.app.ContextImpl"), "sSharedPrefsCache", null)
