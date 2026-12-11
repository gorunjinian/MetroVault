package com.gorunjinian.metrovault.navigation

/** The screens that open a session, and so the only ones shown while none is active. */
internal val SESSION_ENTRY_ROUTES = setOf(Screen.SetupPassword.route, Screen.Unlock.route)

/**
 * Whether AppNavigation may compose its NavHost. With a session, always. Without one, only on a
 * screen that opens a session: any other screen is left out of the composition, and an opaque
 * surface stands in for it until the move to Unlock or setup is made. AppNavigation sets the graph
 * before asking, so the route is known from the first composition on, the one after a recreation
 * included; a null route is not a screen that opens a session, and is left out too.
 */
internal fun showsNavHost(sessionActive: Boolean, route: String?): Boolean =
    sessionActive || route in SESSION_ENTRY_ROUTES

/**
 * Where to navigate once there is no session: to [target] (Unlock, or setup when no main password
 * is left), unless [current] is that screen already, in which case null. A lock from inside the
 * app opens Unlock itself, and a second Unlock entry would drop the first one's manual-lock mark
 * and auto-open the fingerprint prompt; but when that lock ends a duress session, [target] is
 * setup and the move is still made.
 */
internal fun moveAfterSessionEnd(target: String, current: String?): String? =
    target.takeIf { it != current }
