package com.gorunjinian.metrovault.bitcoin

import com.gorunjinian.metrovault.domain.service.bitcoin.OutsideAccountKey
import com.gorunjinian.metrovault.domain.service.bitcoin.SeedAccount
import com.gorunjinian.metrovault.domain.service.bitcoin.SignMessageRequest
import com.gorunjinian.metrovault.feature.wallet.details.SignMessageViewModel.UiState
import com.gorunjinian.vaultovich.Bip322
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.Crypto
import com.gorunjinian.vaultovich.DataEntry
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Global
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.KeyPathWithMaster
import com.gorunjinian.vaultovich.MnemonicCode
import com.gorunjinian.vaultovich.Output
import com.gorunjinian.vaultovich.PrivateKey
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.TaprootBip32DerivationPath
import com.gorunjinian.vaultovich.XonlyPublicKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A message-signing request can name any key of the seed, as text (`signmessage`, Coinkite JSON) or
 * as a BIP-322 message PSBT. One that isn't the open wallet's own is signed only once the user has
 * been told and has confirmed it.
 */
class OutsideAccountKeyTest {

    private val master = DeterministicWallet.generate(
        MnemonicCode.toSeed("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "), "")
    )
    private val account = SeedAccount(master, "m/84'/0'/0'")

    private fun key(path: String): PublicKey = master.derivePrivateKey(KeyPath(path)).publicKey

    /** The warning for a text request, as Sign Message asks for it. */
    private fun textWarning(text: String): String? {
        val request = SignMessageRequest.parse(text)
        assertNotNull("premise: $text is a request", request)
        return OutsideAccountKey.warning(request!!.keyPath, account.path)
    }

    /** A BIP-322 message request for the address [script] makes. */
    private fun messagePsbt(
        script: List<ScriptElt>,
        claims: Map<PublicKey, KeyPathWithMaster> = emptyMap(),
        taproot: Map<XonlyPublicKey, TaprootBip32DerivationPath> = emptyMap(),
        unknown: List<DataEntry> = emptyList(),
    ): Psbt {
        val toSpend = Bip322.toSpend(ByteVector(Script.write(script)), MESSAGE)
        val label = DataEntry(ByteVector(byteArrayOf(Bip322.PSBT_GLOBAL_GENERIC_SIGNED_MESSAGE)), ByteVector(MESSAGE.encodeToByteArray()))
        return Psbt(
            Global(0, Bip322.toSign(toSpend), emptyList(), listOf(label)),
            listOf(
                Input.WitnessInput.PartiallySignedWitnessInput(
                    toSpend.txOut[0], null, null, emptyMap(), claims, null, null,
                    emptySet(), emptySet(), emptySet(), emptySet(), null, taproot, taproot.keys.firstOrNull(), unknown
                )
            ),
            listOf(Output.UnspecifiedOutput(emptyMap(), null, emptyMap(), emptyList()))
        )
    }

    private fun p2wpkhRequest(path: String, declared: String? = path) = messagePsbt(
        Script.pay2wpkh(key(path)),
        declared?.let { mapOf(key(path) to KeyPathWithMaster(account.fingerprint, KeyPath(it))) } ?: emptyMap()
    )

    @Test
    fun theWalletsOwnAddressesNeedNoConfirmation() {
        assertNull(textWarning("signmessage m/84h/0h/0h/0/5 ascii:x"))
        assertNull(textWarning("""{"msg":"x","subpath":"m/84'/0'/0'/1/0"}"""))
        assertNull(OutsideAccountKey.warning(p2wpkhRequest("m/84'/0'/0'/0/5"), account))
        assertNull(OutsideAccountKey.warning(p2wpkhRequest("m/84'/0'/0'/1/0"), account))
    }

    @Test
    fun aTextRequestForAnyOtherKeyNamesItAndTheWalletsOwn() {
        val outside = listOf(
            "m/84h/0h/1h/0/5",  // another account
            "m/49h/0h/0h/0/5",  // another address type
            "m/84h/1h/0h/0/5",  // the other network
            "m/84h/0h/0h",      // the account key itself
            "m/84h/0h/0h/2/5",  // below the account, but no address of it
            "m/84h/0h/0h/0/5h",
            "m/84h/0h/0h/0/5/6",
            "m/0h/7",
        )
        for (path in outside) {
            val warning = textWarning("signmessage $path ascii:x")
            assertNotNull(path, warning)
            assertTrue(path, warning!!.contains("the key at $path,") && warning.contains("m/84h/0h/0h/0/…"))
        }
    }

    @Test
    fun theMasterKeyIsCalledThat() {
        val text = textWarning("""{"msg":"x","subpath":"m"}""")!!
        assertTrue(text, text.contains("your master key (m)") && text.contains("fingerprint"))
        assertEquals(text, OutsideAccountKey.warning(p2wpkhRequest("m"), account))
    }

    @Test
    fun aMessagePsbtForAnotherAccountOrAddressTypeIsWarnedAboutToo() {
        val otherAccount = OutsideAccountKey.warning(p2wpkhRequest("m/84'/0'/1'/0/0"), account)
        assertTrue("$otherAccount", otherAccount.orEmpty().contains("m/84h/0h/1h/0/0"))

        val path = "m/86'/0'/0'/0/0"
        val internalKey = XonlyPublicKey(key(path))
        val taproot = messagePsbt(
            Script.pay2tr(internalKey.outputKey(Crypto.TaprootTweak.NoScriptTweak).first),
            taproot = mapOf(internalKey to TaprootBip32DerivationPath(emptyList(), account.fingerprint, KeyPath(path)))
        )
        val warning = OutsideAccountKey.warning(taproot, account)
        assertTrue("$warning", warning.orEmpty().contains("m/86h/0h/0h/0/0"))
    }

    @Test
    fun aMessagePsbtIsJudgedByTheKeyThatSignsNotThePathItDeclares() {
        // The signer finds the key at a standard path near the declared one, or by its address
        val disguised = OutsideAccountKey.warning(p2wpkhRequest("m/84'/0'/1'/0/0", declared = "m/84'/0'/0'/0/0"), account)
        assertTrue("$disguised", disguised.orEmpty().contains("m/84h/0h/1h/0/0"))
        assertNull(OutsideAccountKey.warning(p2wpkhRequest("m/84'/0'/0'/0/5", declared = null), account))
        assertNull(OutsideAccountKey.warning(p2wpkhRequest("m/84'/0'/0'/0/5", declared = "m/48'/0'/0'/0/5"), account))
    }

    @Test
    fun aSilentPaymentWalletsOwnRequestNeedsNoConfirmation() {
        val wallet = SeedAccount(master, "m/352'/0'/0'")
        val spendPath = "m/352'/0'/0'/0'/0"
        val spendKey = master.derivePrivateKey(KeyPath(spendPath)).privateKey
        val tweak = ByteVector32("0303030303030303030303030303030303030303030303030303030303030303")
        val request = messagePsbt(
            Script.pay2tr((spendKey + PrivateKey(tweak)).xOnlyPublicKey()),
            taproot = mapOf(XonlyPublicKey(spendKey.publicKey()) to TaprootBip32DerivationPath(emptyList(), wallet.fingerprint, KeyPath(spendPath))),
            unknown = listOf(DataEntry(ByteVector("20"), ByteVector(tweak.toByteArray())))
        )
        assertNull(OutsideAccountKey.warning(request, wallet))
    }

    @Test
    fun theWarningLastsOnlyAsLongAsItsRequest() {
        val request = SignMessageRequest.parse("signmessage m/0h/7 ascii:x")
        assertEquals("why", UiState(pendingSignRequest = request, stagedKeyWarning = "why").keyWarning)
        assertEquals("why", UiState(pendingMessagePsbt = p2wpkhRequest("m"), stagedKeyWarning = "why").keyWarning)
        assertNull(UiState(stagedKeyWarning = "why").keyWarning)
    }

    private companion object {
        const val MESSAGE = "This address is mine."
    }
}
