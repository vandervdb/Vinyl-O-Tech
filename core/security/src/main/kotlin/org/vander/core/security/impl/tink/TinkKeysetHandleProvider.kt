package org.vander.core.security.impl.tink

import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.aead.AeadConfig
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.vander.core.logger.Logger
import org.vander.core.security.api.KeysetRepository
import org.vander.core.security.di.MasterKeyAead
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "TinkKeysetHandleProvider"
private const val DATA_KEYSET_TEMPLATE = "AES256_GCM"
private val KEYSET_ASSOCIATED_DATA = "core-security-keyset".toByteArray()
private val PROBE = "core-security-probe".toByteArray()
private val PROBE_AD = "core-security-probe-ad".toByteArray()

// KeysetHandle.getPrimitive(Class) is deprecated in favor of the explicit-Configuration
// overload; RegistryConfiguration.get() reproduces the exact same (registry-based) behavior.
// Shared by TinkCryptoEngine and by this module's tests.
internal fun KeysetHandle.aead(): Aead = getPrimitive(RegistryConfiguration.get(), Aead::class.java)

/**
 * Provides the [KeysetHandle] used by [org.vander.core.security.impl.tink.TinkCryptoEngine]
 * to encrypt/decrypt app data (the "DEK" in an envelope-encryption scheme).
 *
 * [masterKeyAead] is injected rather than instantiated here (Dependency
 * Inversion): production wires an Android-Keystore-backed [Aead] (the "KEK",
 * hardware-backed, never leaves the device's secure hardware), while unit
 * tests can pass a plain in-memory Tink [Aead] — same contract, no need for
 * Robolectric or a real device to test this class's orchestration logic.
 *
 * The DEK itself never touches disk in cleartext: [TinkProtoKeysetFormat]
 * serializes AND encrypts it with [masterKeyAead] in one call before handing
 * the bytes to [keysetRepository], which only ever sees an opaque blob.
 *
 * `@Singleton` is what makes the cache below meaningful: unscoped, every injection point
 * would get its own instance, hence its own empty cache and its own chance to race.
 */
@Singleton
class TinkKeysetHandleProvider
    @Inject
    constructor(
        private val keysetRepository: KeysetRepository,
        @param:MasterKeyAead private val masterKeyAead: Aead,
        private val logger: Logger,
    ) {
        /**
         * Guards [loadOrGenerate] so the read-then-generate-then-write sequence runs once.
         *
         * Without it, two concurrent callers on a fresh install both read `null`, both
         * generate a keyset, and the last write wins — everything encrypted with the losing
         * keyset becomes permanently undecryptable.
         *
         * A [Mutex] and not `synchronized`: the guarded operations are `suspend`, and a
         * blocking lock would hold the dispatcher's thread while waiting on disk I/O.
         */
        private val mutex = Mutex()

        /** Keeps the keyset off the disk-and-Keystore path after the first call. */
        private var cachedHandle: KeysetHandle? = null

        init {
            AeadConfig.register()
        }

        suspend fun getOrCreateKeysetHandle(): KeysetHandle =
            cachedHandle ?: mutex.withLock {
                // Re-checked inside the lock: a caller that waited here may find the handle
                // already loaded by the one that held it.
                cachedHandle ?: loadOrGenerate().also { cachedHandle = it }
            }

        private suspend fun loadOrGenerate(): KeysetHandle {
            val storedKeyset = keysetRepository.read()
            if (storedKeyset != null) {
                try {
                    return TinkProtoKeysetFormat.parseEncryptedKeyset(
                        storedKeyset,
                        masterKeyAead,
                        KEYSET_ASSOCIATED_DATA,
                    )
                } catch (e: GeneralSecurityException) {
                    // Two very different causes raise the same exception. The keyset can be
                    // undecryptable for good (restored from a backup onto a new install, or its
                    // master key was invalidated), and then keeping it would fail every call. Or
                    // the Keystore can be failing for a moment, which it does on some devices,
                    // and then replacing the keyset would destroy every token it protects.
                    // A round trip through the master key tells them apart.
                    if (!masterKeyWorks()) {
                        logger.e(TAG, "Keystore unavailable, keeping the stored keyset", e)
                        throw KeystoreUnavailableException(e)
                    }
                    logger.e(TAG, "Stored keyset could not be decrypted, generating a new one", e)
                } catch (e: ProviderException) {
                    // A Keystore failure surfaced as a RuntimeException: transient as well.
                    logger.e(TAG, "Keystore failure while reading the keyset", e)
                    throw KeystoreUnavailableException(e)
                }
            }

            val handle = KeysetHandle.generateNew(KeyTemplates.get(DATA_KEYSET_TEMPLATE))
            keysetRepository.write(
                TinkProtoKeysetFormat.serializeEncryptedKeyset(handle, masterKeyAead, KEYSET_ASSOCIATED_DATA),
            )
            return handle
        }

        /** Encrypts then decrypts a probe with the master key; false on any Keystore failure. */
        @Suppress("TooGenericExceptionCaught") // Keystore failures surface as several unrelated types.
        private fun masterKeyWorks(): Boolean =
            try {
                masterKeyAead.decrypt(masterKeyAead.encrypt(PROBE, PROBE_AD), PROBE_AD).contentEquals(PROBE)
            } catch (e: GeneralSecurityException) {
                logger.e(TAG, "Master key probe failed", e)
                false
            } catch (e: RuntimeException) {
                logger.e(TAG, "Master key probe failed", e)
                false
            }
    }

/**
 * The Android Keystore could not be used right now. An [IOException] on purpose: callers
 * already treat those as transient (retry, do not clear), which is what this is.
 */
class KeystoreUnavailableException(
    cause: Throwable,
) : IOException("Android Keystore unavailable", cause)
