package com.gorunjinian.metrovault.navigation

/** The screens that open a session, and so the only ones shown while none is active. */
internal val SESSION_ENTRY_ROUTES = setOf(Screen.SetupPassword.route, Screen.Unlock.route)

/**
 * Whether AppNavigation may compose its NavHost. With a session, always. Without one, only on a
 * screen that opens a session: any other screen is left out of the composition, and an opaque
 * surface stands in for it until the move to Unlock or setup is made. A null route means the
 * NavHost has not set its graph yet, and it has to compose to do that.
 */
internal fun showsNavHost(sessionActive: Boolean, route: String?): Boolean =
    sessionActive || route == null || route in SESSION_ENTRY_ROUTES
