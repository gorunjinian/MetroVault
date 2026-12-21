package com.gorunjinian.metrovault.data.model

import com.gorunjinian.metrovault.domain.service.scan.ScanWallet
import org.junit.Assert.assertEquals
import org.junit.Test

/** The network the wallet list, the details screen and the scan router show a wallet on. */
class WalletNetworkTest {

    private fun wallet(path: String, config: MultisigConfig? = null) = WalletMetadata(
        id = "w", name = "w", derivationPath = path, masterFingerprint = "1a2b3c4d", hasPassphrase = false,
        createdAt = 0, isMultisig = config != null, multisigConfig = config
    )

    private fun setup(path: String, xpub: String) = MultisigConfig(
        m = 2, n = 3, cosigners = List(3) { CosignerInfo(xpub, "0000000$it", path, isLocal = it == 0) },
        localKeyFingerprints = emptyList(), scriptType = MultisigScriptType.P2WSH, rawDescriptor = ""
    )

    private fun assertTestnet(expected: Boolean, wallet: WalletMetadata) {
        assertEquals(wallet.toString(), expected, wallet.isTestnet())
        assertEquals(wallet.toString(), expected, ScanWallet.of(wallet).isTestnet)
    }

    /** A multisig is stored with the path "multisig/2of3", which names no network. */
    @Test
    fun aMultisigIsOnTheNetworkOfItsCosigners() {
        assertTestnet(true, wallet("multisig/2of3", setup("48h/1h/0h/2h", "tpubCosigner")))
        assertTestnet(false, wallet("multisig/2of3", setup("48h/0h/0h/2h", "xpubCosigner")))
        // BIP-45 paths have no coin type, so the key says
        assertTestnet(true, wallet("multisig/2of3", setup("45h", "tpubCosigner")))
    }

    @Test
    fun aSingleKeyWalletIsOnTheNetworkOfItsPath() {
        for (purpose in listOf(44, 49, 84, 86, 352)) {
            assertTestnet(true, wallet("m/$purpose'/1'/0'"))
            assertTestnet(false, wallet("m/$purpose'/0'/1'"))
        }
    }
}
