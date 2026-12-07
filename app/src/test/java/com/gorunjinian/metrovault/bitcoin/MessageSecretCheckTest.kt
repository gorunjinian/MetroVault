package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.domain.service.bitcoin.MessageSecretCheck
import com.gorunjinian.vaultovich.Base58
import com.gorunjinian.vaultovich.Base58Check
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.MnemonicCode
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sign Message's check of a message the scanner never saw: the one a BIP-322 message-signing PSBT
 * carries, and one typed or pasted into the field (issue #36).
 */
class MessageSecretCheckTest {

    // BIP-39 test vector: a valid 12-word seed.
    private val seed = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" ")
    private val key = ByteArray(32) { (it + 1).toByte() }

    private fun assertRefused(message: String, naming: String) {
        val reason = MessageSecretCheck.refusal(message)
        assertTrue("expected a refusal naming $naming for \"$message\", got $reason", reason?.contains(naming) == true)
    }

    @Test
    fun seedWordsAreNotSigned() {
        val joined = seed.joinToString(" ")
        assertRefused(joined, "seed words")
        assertRefused(joined.replaceFirst("abandon", "abandn"), "seed words")
        assertRefused(seed.mapIndexed { i, word -> "${i + 1}. $word" }.joinToString("\n"), "seed words")
        assertRefused("My backup, in case I forget: $joined", "seed words")
    }

    @Test
    fun privateKeysAreNotSigned() {
        assertRefused(Base58Check.encode(Base58.Prefix.SecretKey, key + 1.toByte()), "private key")
        assertRefused("p2wpkh:" + Base58Check.encode(Base58.Prefix.SecretKeyTestnet, key + 1.toByte()), "private key")
        val xprv = DeterministicWallet.generate(MnemonicCode.toSeed(seed, "")).encode(DeterministicWallet.xprv)
        assertRefused("backup $xprv", "private key")
    }

    @Test
    fun ordinaryMessagesAreSigned() {
        assertNull(MessageSecretCheck.refusal(""))
        assertNull(MessageSecretCheck.refusal("Hello World"))
        assertNull(MessageSecretCheck.refusal("I control bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu as of block 870000."))
        assertNull(MessageSecretCheck.refusal(seed.take(11).joinToString(" ")))
    }
}
