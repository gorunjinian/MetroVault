package com.gorunjinian.metrovault.core.storage

import com.gorunjinian.metrovault.core.crypto.KeyDerivation
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Checks a password typed on the unlock screen against the three password
 * records (main, decoy and duress) with the same amount of work, whatever the
 * setup and whichever record matches.
 *
 * Checking records one at a time and stopping at a match made the answer's
 * timing a tell. A wrong password cost one PBKDF2 run per stored record, so a
 * slower "Incorrect password" meant a decoy or duress password existed. A
 * decoy unlock took twice as long as a main one, showing that another record
 * came first. Here every attempt derives against all three:
 * - a missing record costs a derivation against a random salt;
 * - a record stored with fewer iterations than the current count (older
 *   releases used fewer) is topped up with a throwaway derivation for the
 *   difference.
 *
 * So each record costs the same, PBKDF2 being linear in its iteration count.
 * The three run in parallel, so an unlock still takes about as long as one
 * derivation.
 */
internal object UnlockRecordCheck {

    /** Master keys of the records the password matched. The caller calls [wipe]. */
    class Matches(val main: ByteArray?, val decoy: ByteArray?, val duress: ByteArray?) {
        fun wipe() {
            main?.fill(0)
            decoy?.fill(0)
            duress?.fill(0)
        }
    }

    /**
     * @param iterations the work every record costs: the iteration count of new records
     * @param derive PBKDF2, replaceable in tests to count the work
     */
    fun check(
        password: String,
        main: PasswordHash?,
        decoy: PasswordHash?,
        duress: PasswordHash?,
        iterations: Int,
        derive: (password: String, salt: ByteArray, iterations: Int) -> ByteArray = KeyDerivation::pbkdf2
    ): Matches {
        val records = listOf(main, decoy, duress)
        val pool = Executors.newFixedThreadPool(records.size)
        try {
            val futures = records.map { record ->
                pool.submit(Callable { deriveAndMatch(password, record, iterations, derive) })
            }
            // Wait for every derivation, failed ones included: answering
            // before the others finish would bring the timing tell back
            val keys = futures.map { future ->
                try {
                    future.get()
                } catch (_: Exception) {
                    null
                }
            }
            return Matches(keys[0], keys[1], keys[2])
        } finally {
            pool.shutdown()
        }
    }

    /** The master key when [password] matches [record], else null; [iterations] of work either way. */
    private fun deriveAndMatch(
        password: String,
        record: PasswordHash?,
        iterations: Int,
        derive: (String, ByteArray, Int) -> ByteArray
    ): ByteArray? {
        if (record == null) {
            derive(password, randomSalt(), iterations).fill(0)
            return null
        }

        val masterKey = try {
            derive(password, record.salt, record.iterations)
        } catch (_: Exception) {
            // A corrupt iteration count: no match, but still the same work
            derive(password, randomSalt(), iterations).fill(0)
            return null
        }
        if (record.iterations < iterations) {
            derive(password, randomSalt(), iterations - record.iterations).fill(0)
        }

        val matches = if (record.version >= PasswordHash.VERSION_VERIFIER) {
            val verifier = KeyDerivation.deriveVerifier(masterKey)
            try {
                MessageDigest.isEqual(verifier, record.hash)
            } finally {
                verifier.fill(0)
            }
        } else {
            MessageDigest.isEqual(masterKey, record.hash)
        }
        if (!matches) {
            masterKey.fill(0)
            return null
        }
        return masterKey
    }

    private fun randomSalt(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
}
