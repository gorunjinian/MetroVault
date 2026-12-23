package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.domain.service.bitcoin.OutputScripts
import com.gorunjinian.metrovault.domain.service.bitcoin.WalletMessageSigner
import com.gorunjinian.vaultovich.Bip322
import com.gorunjinian.vaultovich.Block
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.MessageSigning
import com.gorunjinian.vaultovich.MessageSigning.SignatureFormat
import com.gorunjinian.vaultovich.PrivateKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifying finds the address's network, and reads a bech32 address written in upper case. */
class VerifyMessageAddressTest {

    private val key = PrivateKey(ByteVector32("01".repeat(32)))
    private val chains = listOf(
        Block.LivenetGenesisBlock.hash, Block.Testnet4GenesisBlock.hash, Block.RegtestGenesisBlock.hash
    )
    private val message = "Hello World"

    private fun valid(address: String, signature: String, format: SignatureFormat) =
        WalletMessageSigner.verify(address, message, signature, format).isValid

    @Test
    fun aSegwitAddressIsReadInEitherCaseOnEveryNetwork() {
        for (chain in chains) {
            val address = key.publicKey().p2wpkhAddress(chain)
            val bip322 = Bip322.signSimple(address, message, key, chain)
            val bip137 = MessageSigning.signMessage(message, key, SignatureFormat.BIP137, MessageSigning.AddressType.P2WPKH)
            for (written in listOf(address, address.uppercase(), " ${address.uppercase()}\n")) {
                assertTrue(written, valid(written, bip322, SignatureFormat.BIP322))
                assertTrue(written, valid(written, bip137, SignatureFormat.BIP137))
            }
            // BIP-173 refuses mixed case
            assertFalse(valid(address.take(8).uppercase() + address.drop(8), bip322, SignatureFormat.BIP322))
        }
    }

    @Test
    fun aBase58AddressKeepsItsCase() {
        val signature = MessageSigning.signMessage(message, key, SignatureFormat.ELECTRUM, MessageSigning.AddressType.P2PKH)
        for (chain in chains.take(2)) {
            val address = key.publicKey().p2pkhAddress(chain)
            assertTrue(address, valid(address, signature, SignatureFormat.ELECTRUM))
            assertFalse(valid(address.uppercase(), signature, SignatureFormat.ELECTRUM))
        }
    }

    @Test
    fun anInvalidAddressIsOnNoNetworkAndVerifiesNothing() {
        val address = key.publicKey().p2wpkhAddress(chains[1])
        val signature = Bip322.signSimple(address, message, key, chains[1])
        for (broken in listOf("", "hello", address.dropLast(1), address.dropLast(1) + "b")) {
            assertNull(broken, OutputScripts.chainOf(broken))
            assertFalse(broken, valid(broken, signature, SignatureFormat.BIP322))
        }
        for (chain in chains) assertEquals(chain, OutputScripts.chainOf(key.publicKey().p2wpkhAddress(chain)))
    }
}
