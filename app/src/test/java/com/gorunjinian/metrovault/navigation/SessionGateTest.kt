package com.gorunjinian.metrovault.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The session gate in AppNavigation: once the session has ended, which every pause does, no screen
 * but Unlock and setup may stay composed. A screen left composed is drawn again when the window
 * comes back, before the move to Unlock, with whatever it held: seed words, a SeedQR, a root key.
 *
 * The gate is an allow-list, so a screen added later is left out without a session by construction.
 * What the composition and the window do is checked on a device, not here.
 */
class SessionGateTest {

    private val secretScreens = listOf(Screen.SeedPhrase, Screen.SeedQR, Screen.RootKey, Screen.AddressDetail, Screen.SPAddress)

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
    fun `the NavHost composes before it has a destination`() {
        // It sets its graph, and with it the first destination, only once composed
        assertTrue(showsNavHost(sessionActive = false, route = null))
        assertTrue(showsNavHost(sessionActive = true, route = null))
    }
}
