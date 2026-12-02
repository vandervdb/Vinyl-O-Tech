package org.vander.core.security.impl.tink

import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.aead.AeadConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.vander.core.logger.test.FakeLogger
import java.security.GeneralSecurityException
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TinkKeysetHandleProviderTest {
    // Stand-in for the Android-Keystore-backed master key: a real, independent
    // Tink AEAD generated in memory. Same contract as the production key, just
    // not hardware-backed — exercises the real (de)serialization/encryption
    // code paths without needing Robolectric or a device.
    private lateinit var masterKeyAead: Aead

    @Before
    fun setUp() {
        AeadConfig.register()
        masterKeyAead = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM")).aead()
    }

    @Test
    fun `getOrCreateKeysetHandle generates and persists a keyset when nothing was stored`() =
        runTest {
            val repository = FakeKeysetRepository()
            val provider = TinkKeysetHandleProvider(repository, masterKeyAead, FakeLogger())

            provider.getOrCreateKeysetHandle()

            assertNotNull(repository.read())
        }

    @Test
    fun `getOrCreateKeysetHandle reuses the same key across provider instances`() =
        runTest {
            val repository = FakeKeysetRepository()
            val firstHandle =
                TinkKeysetHandleProvider(
                    repository,
                    masterKeyAead,
                    FakeLogger(),
                ).getOrCreateKeysetHandle()
            val secondHandle =
                TinkKeysetHandleProvider(
                    repository,
                    masterKeyAead,
                    FakeLogger(),
                ).getOrCreateKeysetHandle()

            val plainText = "spotify-access-token".toByteArray()
            val encrypted = firstHandle.aead().encrypt(plainText, byteArrayOf())
            val decrypted = secondHandle.aead().decrypt(encrypted, byteArrayOf())

            assertContentEquals(plainText, decrypted)
        }

    @Test
    fun `getOrCreateKeysetHandle does not overwrite an existing keyset`() =
        runTest {
            val repository = FakeKeysetRepository()
            TinkKeysetHandleProvider(repository, masterKeyAead, FakeLogger()).getOrCreateKeysetHandle()
            val storedAfterFirstCall = repository.read()

            TinkKeysetHandleProvider(repository, masterKeyAead, FakeLogger()).getOrCreateKeysetHandle()

            assertContentEquals(storedAfterFirstCall, repository.read())
        }

    @Test
    fun `getOrCreateKeysetHandle replaces a keyset the master key can no longer decrypt`() =
        runTest {
            // What an Auto Backup restore leaves behind: the keyset file comes back, the
            // Keystore master key that encrypted it does not.
            val repository = FakeKeysetRepository()
            val lostMasterKey = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM")).aead()
            TinkKeysetHandleProvider(repository, lostMasterKey, FakeLogger()).getOrCreateKeysetHandle()
            val restoredKeyset = repository.read()
            val logger = FakeLogger()

            val handle = TinkKeysetHandleProvider(repository, masterKeyAead, logger).getOrCreateKeysetHandle()

            val plainText = "spotify-access-token".toByteArray()
            assertContentEquals(
                plainText,
                handle.aead().decrypt(handle.aead().encrypt(plainText, byteArrayOf()), byteArrayOf()),
            )
            assertFalse(restoredKeyset.contentEquals(repository.read()))
            assertTrue(
                logger.contains(FakeLogger.Entry.Level.ERROR, "TinkKeysetHandleProvider", "could not be decrypted"),
            )
        }

    @Test
    fun `a Keystore failure keeps the stored keyset and reports a transient error`() =
        runTest {
            // The case that used to destroy every stored token: the master key is fine, the
            // Keystore just failed for a moment.
            val repository = FakeKeysetRepository()
            TinkKeysetHandleProvider(repository, masterKeyAead, FakeLogger()).getOrCreateKeysetHandle()
            val stored = repository.read()
            val flaky = FlakyAead(masterKeyAead, failuresLeft = 2)

            assertFailsWith<KeystoreUnavailableException> {
                TinkKeysetHandleProvider(repository, flaky, FakeLogger()).getOrCreateKeysetHandle()
            }

            assertContentEquals(stored, repository.read())
        }

    @Test
    fun `the next call after a Keystore failure reads the same keyset`() =
        runTest {
            val repository = FakeKeysetRepository()
            val first = TinkKeysetHandleProvider(repository, masterKeyAead, FakeLogger()).getOrCreateKeysetHandle()
            val provider =
                TinkKeysetHandleProvider(repository, FlakyAead(masterKeyAead, failuresLeft = 2), FakeLogger())

            assertFailsWith<KeystoreUnavailableException> { provider.getOrCreateKeysetHandle() }
            val second = provider.getOrCreateKeysetHandle()

            val plainText = "spotify-refresh-token".toByteArray()
            assertContentEquals(
                plainText,
                second.aead().decrypt(first.aead().encrypt(plainText, byteArrayOf()), byteArrayOf()),
            )
        }

    /** A master key whose first [failuresLeft] calls fail, as a busy Keystore does. */
    private class FlakyAead(
        private val delegate: Aead,
        private var failuresLeft: Int,
    ) : Aead {
        override fun encrypt(
            plaintext: ByteArray,
            associatedData: ByteArray,
        ): ByteArray {
            failIfFlaky()
            return delegate.encrypt(plaintext, associatedData)
        }

        override fun decrypt(
            ciphertext: ByteArray,
            associatedData: ByteArray,
        ): ByteArray {
            failIfFlaky()
            return delegate.decrypt(ciphertext, associatedData)
        }

        private fun failIfFlaky() {
            if (failuresLeft-- > 0) throw GeneralSecurityException("Keystore operation failed")
        }
    }
}
