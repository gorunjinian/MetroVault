package com.gorunjinian.metrovault.core.crypto

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.domain.Wallet

/**
 * Manages memory security for the application.
 * Monitors lifecycle events and memory conditions to wipe sensitive data.
 */
class SecureMemoryManager private constructor(application: Application) : ComponentCallbacks2 {

    private var wallet: Wallet? = null

    init {
        application.registerComponentCallbacks(this)
    }

    fun setWallet(wallet: Wallet) {
        this.wallet = wallet
    }

    fun performEmergencyWipe() {
        AppLog.w(TAG) { "Performing emergency memory wipe" }
        wallet?.emergencyWipe()
        // Suggest garbage collection
        System.gc()
    }

    /**
     * The app is out of sight from [ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN] up, so everything
     * sensitive goes. MainActivity's pause has normally locked the app already.
     */
    override fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) performEmergencyWipe()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        // No-op
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        AppLog.w(TAG) { "Low memory warning - wiping sensitive data" }
        performEmergencyWipe()
    }

    companion object {
        private const val TAG = "SecureMemoryManager"
        
        @Volatile
        private var instance: SecureMemoryManager? = null

        fun initialize(application: Application): SecureMemoryManager {
            return instance ?: synchronized(this) {
                instance ?: SecureMemoryManager(application).also { instance = it }
            }
        }
    }
}
