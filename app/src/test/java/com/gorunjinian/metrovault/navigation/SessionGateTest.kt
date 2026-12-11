package com.gorunjinian.metrovault.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The session gate in AppNavigation: once the session has ended, which every pause does, no screen
 * but Unlock and setup may stay composed. A screen left composed is drawn again when the window
 * comes back, before the move to Unlock, with whatever it held: seed words, a SeedQR, a root key.
 * Then the move after the session ends, which the lock buttons rely on too.
 *
 * The gate is an allow-list, so a screen added later is left out without a session by construction.
 * What the composition and the window do is checked on a device, not here.
 */
class SessionGateTest {

    private val secretScreens = listOf(
        Screen.SeedPhrase, Screen.SeedQR, Screen.RootKey, Screen.AddressDetail, Screen.SPAddress,
        Screen.CreateWallet, Screen.ImportWallet
    )

    @Test
    fun `only unlock and setup open without a session`() {
        assertEquals(setOf(Screen.Unlock.route, Screen.SetupPassword.route), SESSION_ENTRY_ROUTES)
    }

    @Test
    fun `without a session the screens that hold secrets are left out of the composition`() {
        for (screen in secretScreens) {
            assertFalse(screen.route, showsNavHost(sessionActive = false, route = screen.route))
        }
    }

    @Test
    fun `unlock and setup stay composed without a session`() {
        // A biometric prompt or a wipe after failed attempts must not take the unlock screen away
        assertTrue(showsNavHost(sessionActive = false, route = Screen.Unlock.route))
        assertTrue(showsNavHost(sessionActive = false, route = Screen.SetupPassword.route))
    }

    @Test
    fun `with a session the screens are composed`() {
        for (screen in secretScreens + Screen.Home) {
            assertTrue(screen.route, showsNavHost(sessionActive = true, route = screen.route))
        }
    }

    @Test
    fun `without a session an unknown destination is left out`() {
        // AppNavigation sets the graph before the gate reads the route, so null is no longer
        // "the NavHost has yet to compose"; the allow-list does not let it through
        assertFalse(showsNavHost(sessionActive = false, route = null))
        assertTrue(showsNavHost(sessionActive = true, route = null))
    }

    @Test
    fun `a lock on a screen that needs a session moves to unlock`() {
        for (screen in secretScreens + Screen.Home) {
            assertEquals(screen.route, Screen.Unlock.route, moveAfterSessionEnd(Screen.Unlock.route, screen.route))
        }
    }

    @Test
    fun `a lock from inside the app keeps the unlock entry it opened`() {
        // A second Unlock entry would drop the manual-lock mark and auto-open the fingerprint prompt
        assertNull(moveAfterSessionEnd(Screen.Unlock.route, Screen.Unlock.route))
    }

    @Test
    fun `a lock from inside the app that ends a duress session still moves to setup`() {
        // The lock buttons open Unlock themselves, but no main password is left after a duress session
        assertEquals(Screen.SetupPassword.route, moveAfterSessionEnd(Screen.SetupPassword.route, Screen.Unlock.route))
    }

    @Test
    fun `nothing moves when setup is on display already`() {
        assertNull(moveAfterSessionEnd(Screen.SetupPassword.route, Screen.SetupPassword.route))
    }
}
