package com.gorunjinian.metrovault.crypto

import com.gorunjinian.metrovault.core.crypto.SecureSeedCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A session passphrase is turned into a seed (BIP-39, 2048 rounds) before it is kept for the
 * session, and the session can end meanwhile: the lock clears the cache. A seed stored after that
 * clear would let the passphrase wallet open in the next session without the passphrase.
 */
class SecureSeedCacheLateStoreTest {

    private val cache = SecureSeedCache()

    @Test
    fun `a seed derived before a clear is not stored after it`() {
        val since = cache.clearCount() // the passphrase is entered
        cache.clear() // the session ends while the seed is derived

        assertFalse(cache.store("key", "00ff", since))
        assertFalse(cache.containsKey("key"))
        assertNull(cache.get("key"))
    }

    @Test
    fun `a seed with no clear in between is stored`() {
        assertTrue(cache.store("key", "00ff", cache.clearCount()))
        assertEquals("00ff", cache.get("key"))
    }
}
