package com.gorunjinian.metrovault.crypto

import com.gorunjinian.metrovault.core.crypto.KeyDerivation
import com.gorunjinian.metrovault.core.crypto.SessionKeyManager
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * An unlock spends a second or more deriving its key, and the app can be
 * locked meanwhile: onPause clears the session. The session the unlock then
 * starts must not outlive that lock. A password change, which also derives,
 * must move the session to the new key whenever the session is on the old one.
 */
class SessionKeyManagerTest {

    private val sessions = SessionKeyManager.getInstance()
    private val key = ByteArray(32) { 0x11 }
    private val otherKey = ByteArray(32) { 0x22 }
    private val newKey = ByteArray(32) { 0x33 }

    @Before
    @After
    fun clear() {
        sessions.clearSession()
    }

    @Test
    fun `a session whose key was derived across a lock does not start`() {
        val generation = sessions.currentGeneration() // the unlock starts deriving
        sessions.clearSession() // the app is locked meanwhile

        assertFalse(sessions.initializeSessionWithMasterKey(key, generation))
        assertFalse(sessions.isSessionActive.value)
        assertThrows(IllegalStateException::class.java) { sessions.getWalletEncryptionKey() }
    }

    @Test
    fun `a session with no lock during its derivation starts`() {
        val generation = sessions.currentGeneration()

        assertTrue(sessions.initializeSessionWithMasterKey(key, generation))
        assertTrue(sessions.isSessionActive.value)
        assertArrayEquals(KeyDerivation.deriveWalletEncryptionKey(key), sessions.getWalletEncryptionKey())
    }

    @Test
    fun `a refused late start leaves a session opened since untouched`() {
        val late = sessions.currentGeneration()
        sessions.clearSession()
        assertTrue(sessions.initializeSessionWithMasterKey(otherKey, sessions.currentGeneration()))

        assertFalse(sessions.initializeSessionWithMasterKey(key, late))
        assertTrue(sessions.isSessionActive.value)
        assertArrayEquals(KeyDerivation.deriveWalletEncryptionKey(otherKey), sessions.getWalletEncryptionKey())
    }

    // A password change rolls the session to the new key when the session is on the old one. The
    // change runs two derivations, long enough on a slow phone to lock, come back and unlock again
    // with the old password before it commits.

    @Test
    fun `a password change rolls a session that was reopened on the old key meanwhile`() {
        sessions.initializeSessionWithMasterKey(key, sessions.currentGeneration())
        sessions.clearSession() // locked during the change
        sessions.initializeSessionWithMasterKey(key, sessions.currentGeneration()) // unlocked again, old password

        assertTrue(sessions.rollSession(KeyDerivation.deriveWalletEncryptionKey(key), newKey))
        assertArrayEquals(KeyDerivation.deriveWalletEncryptionKey(newKey), sessions.getWalletEncryptionKey())
    }

    @Test
    fun `a password change leaves another vault's session alone`() {
        sessions.initializeSessionWithMasterKey(otherKey, sessions.currentGeneration())

        assertFalse(sessions.rollSession(KeyDerivation.deriveWalletEncryptionKey(key), newKey))
        assertArrayEquals(KeyDerivation.deriveWalletEncryptionKey(otherKey), sessions.getWalletEncryptionKey())
    }

    @Test
    fun `a password change does not reopen a session that has ended`() {
        sessions.initializeSessionWithMasterKey(key, sessions.currentGeneration())
        sessions.clearSession()

        assertFalse(sessions.rollSession(KeyDerivation.deriveWalletEncryptionKey(key), newKey))
        assertFalse(sessions.isSessionActive.value)
        assertThrows(IllegalStateException::class.java) { sessions.getWalletEncryptionKey() }
    }
}
