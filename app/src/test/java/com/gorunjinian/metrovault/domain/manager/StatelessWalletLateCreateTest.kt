package com.gorunjinian.metrovault.domain.manager

import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.domain.service.bitcoin.BitcoinService
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Creating a stateless wallet derives its keys for a while, and the app can be locked meanwhile:
 * the lock wipes the stateless wallet. A wallet whose creation finishes after that wipe must not
 * stay in memory.
 */
class StatelessWalletLateCreateTest {

    private val manager = StatelessWalletManager(BitcoinService())
    private val abandonAbout = List(11) { "abandon" } + "about"

    @Test
    fun `a wallet whose creation a wipe overtook is not kept`() {
        val since = manager.wipeCount() // the import starts deriving
        manager.wipe() // the app is locked meanwhile

        assertNull(manager.create(abandonAbout, "", DerivationPaths.NATIVE_SEGWIT, since = since))
        assertNull(manager.get())
    }

    @Test
    fun `a wallet created with no wipe in between is kept`() {
        val created = manager.create(abandonAbout, "", DerivationPaths.NATIVE_SEGWIT, since = manager.wipeCount())

        assertNotNull(created)
        assertSame(created, manager.get())
    }
}
