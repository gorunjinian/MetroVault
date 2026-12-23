package com.gorunjinian.metrovault.scan

import com.gorunjinian.bcur.UR
import com.gorunjinian.bcur.UREncoder
import com.gorunjinian.bcur.registry.CryptoAccount
import com.gorunjinian.bcur.registry.CryptoCoinInfo
import com.gorunjinian.bcur.registry.CryptoHDKey
import com.gorunjinian.bcur.registry.CryptoKeypath
import com.gorunjinian.bcur.registry.CryptoOutput
import com.gorunjinian.bcur.registry.MultiKey
import com.gorunjinian.bcur.registry.ScriptExpression
import com.gorunjinian.bcur.registry.URAccountDescriptor
import com.gorunjinian.bcur.registry.URCoinInfo
import com.gorunjinian.bcur.registry.URHDKey
import com.gorunjinian.bcur.registry.URKeypath
import com.gorunjinian.bcur.registry.UROutputDescriptor
import com.gorunjinian.bcur.registry.pathcomponent.IndexPathComponent
import com.gorunjinian.metrovault.data.model.Result
import com.gorunjinian.metrovault.domain.service.multisig.BSMS
import com.gorunjinian.metrovault.domain.service.multisig.MultisigDescriptorParser
import com.gorunjinian.metrovault.domain.service.scan.ScanSession
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MnemonicCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A UR key record holds an xpub's fields apart, and the xpub rebuilt from them must be the one the
 * key's wallet shows: users compare the two, and the descriptor checksum covers it (#114). Its
 * parent field is the fingerprint of the key one step up. It used to get the master's.
 */
class UrKeyFieldsTest {

    private class Signer(words: String, passphrase: String = "") {
        val master = DeterministicWallet.generate(MnemonicCode.toSeed(words.split(" "), passphrase))

        fun keyAt(path: String) = master.derivePrivateKey(KeyPath(path)).extendedPublicKey

        /** The key at [path] as a coordinator writes it: its origin from the master, and its parent. */
        fun record(
            path: String,
            parent: ByteArray? = keyAt(path).parent.toBytes(),
            origin: CryptoKeypath? = origin(path)
        ) = CryptoHDKey(
            privateKey = false,
            key = keyAt(path).publickeybytes.toByteArray(),
            chainCode = keyAt(path).chaincode.toByteArray(),
            useInfo = CryptoCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.MAINNET),
            origin = origin,
            children = null,
            parentFingerprint = parent
        )

        /** [record] in the registry types of the newer UR records (BCR-2023-010). */
        fun urRecord(path: String): URHDKey = record(path).let {
            URHDKey(
                privateKey = false,
                key = it.key,
                chainCode = it.chainCode,
                useInfo = URCoinInfo(CryptoCoinInfo.Type.BITCOIN, CryptoCoinInfo.Network.MAINNET),
                origin = URKeypath(it.origin!!.components, it.origin!!.sourceFingerprint, it.origin!!.depth),
                children = null,
                parentFingerprint = it.parentFingerprint
            )
        }

        fun origin(path: String) = KeyPath(path).path.let { steps ->
            CryptoKeypath(
                steps.map { IndexPathComponent((it and 0x7fffffffL).toInt(), DeterministicWallet.isHardened(it)) },
                master.fingerprint().toBytes(),
                steps.size
            )
        }

        private fun Long.toBytes() = ByteArray(4) { i -> (this shr (24 - 8 * i)).toByte() }
    }

    // Public test mnemonics only: the three keys of the report in #114
    private val signer = Signer("abandon ".repeat(11) + "about")
    private val cosigners = listOf(signer, Signer("abandon ".repeat(23) + "art"), Signer("abandon ".repeat(11) + "about", "TREZOR"))

    private fun scan(ur: UR): ScannedPayload = scan(UREncoder.encode(ur))

    private fun scan(frame: String): ScannedPayload {
        val update = ScanSession().receive(frame)
        assertTrue("one frame completes the scan: $update", update is ScanSession.Update.Complete)
        return (update as ScanSession.Update.Complete).scan.payload
    }

    private fun scannedXpub(label: String, ur: UR): String {
        val payload = scan(ur)
        assertTrue("$label: $payload", payload is ScannedPayload.ExtendedKeys)
        return (payload as ScannedPayload.ExtendedKeys).keys.single().xpub
    }

    private fun decode(xpub: String) = DeterministicWallet.ExtendedPublicKey.decode(xpub).second

    @Test
    fun aMultisigQrGivesTheCoordinatorsDescriptorAndChecksum() {
        val output = CryptoOutput(
            listOf(ScriptExpression.WITNESS_SCRIPT_HASH, ScriptExpression.SORTED_MULTISIG),
            MultiKey(2, emptyList(), cosigners.map { it.record("m/48'/0'/0'/2'") })
        )
        val record = UROutputDescriptor("wsh(sortedmulti(2,@0,@1,@2))", keys = cosigners.map { it.urRecord("m/48'/0'/0'/2'") })

        for ((label, ur) in listOf("crypto-output" to output.toUR(), "output-descriptor" to record.toUR())) {
            val payload = scan(ur)
            assertTrue("$label: $payload", payload is ScannedPayload.MultisigSetup)
            val content = (payload as ScannedPayload.MultisigSetup).content
            assertEquals(label, SPARROW_DESCRIPTOR, content)

            // What Verify & Register shows to compare with the coordinator
            val config = when (val parsed = MultisigDescriptorParser().parse(content, emptyList())) {
                is Result.Success -> parsed.value.config
                is Result.Error -> throw AssertionError("$label: refused: ${parsed.error}")
            }
            assertEquals(label, SPARROW_CHECKSUM, BSMS.descriptorChecksum(config.rawDescriptor))
            assertTrue(label, config.cosigners.first().xpub.startsWith("xpub6DkFAXWQ2dHxq"))
        }
    }

    @Test
    fun aSingleKeyIsTheAccountKeyOfItsWallet() {
        val path = "m/84'/0'/0'"
        val fingerprint = signer.record(path).origin!!.sourceFingerprint!!
        val output = CryptoOutput(listOf(ScriptExpression.WITNESS_PUBLIC_KEY_HASH), signer.record(path))
        val descriptor = UROutputDescriptor("wpkh(@0)", keys = listOf(signer.urRecord(path)))

        for ((label, ur) in listOf(
            "crypto-hdkey" to signer.record(path).toUR(),
            "hdkey" to signer.urRecord(path).toUR(),
            "crypto-output" to output.toUR(),
            "output-descriptor" to descriptor.toUR(),
            "crypto-account" to CryptoAccount(fingerprint, listOf(output)).toUR(),
            "account-descriptor" to URAccountDescriptor(fingerprint, listOf(descriptor)).toUR()
        )) {
            assertEquals(label, BIP84_ACCOUNT_XPUB, scannedXpub(label, ur))
        }
    }

    /** BCR-2020-007's second example: a depth-5 key that names its parent and no master. */
    @Test
    fun theSpecificationsExampleGivesItsTpub() {
        val payload = scan(
            "ur:hdkey/onaxhdclaojlvoechgferkdpqdiabdrflawshlhdmdcemtfnlrctghchbdolvwsednvdztbgolaahdcxtottgostdkhfdahdlykkec" +
                "bbweskrymwflvdylgerkloswtbrpfdbsticmwylklpahtantjsoyaoadamtantjooyadlecsdwykadykadykaewkadwkaycywlcscewfjnkpvllt"
        )
        assertTrue("$payload", payload is ScannedPayload.ExtendedKeys)
        assertEquals(
            "tpubDHW3GtnVrTatx38EcygoSf9UhUd9Dx1rht7FAL8unrMo8r2NWhJuYNqDFS7cZFVbDaxJkV94MLZAr86XFPsAPYcoHWJ7sWYsrmHDw5sKQ2K",
            (payload as ScannedPayload.ExtendedKeys).keys.single().xpub
        )
    }

    @Test
    fun aRecordWithoutAParentNamesNoneUnlessItsOriginDoes() {
        // Three steps from the master, so the origin's fingerprint isn't the parent's
        assertEquals(0L, decode(scannedXpub("account", signer.record("m/84'/0'/0'", parent = null).toUR())).parent)

        // One step from it, so it is, and the record may leave the parent out (BCR-2020-007)
        val child = scannedXpub("child", signer.record("m/84'", parent = null).toUR())
        assertEquals(signer.keyAt("m/84'").encode(DeterministicWallet.xpub), child)
    }

    @Test
    fun aKeyOfUnknownOriginStillScans() {
        val account = signer.keyAt("m/84'/0'/0'")
        for ((label, origin) in listOf(
            "no origin" to null,
            "an origin of zeros" to CryptoKeypath(emptyList(), ByteArray(4))
        )) {
            // Its depth is unknown and written as 0, where BIP-32 allows no parent fingerprint
            val decoded = decode(scannedXpub(label, signer.record("m/84'/0'/0'", origin = origin).toUR()))
            assertEquals(label, 0, decoded.depth)
            assertEquals(label, 0L, decoded.parent)
            assertEquals(label, account.publickeybytes, decoded.publickeybytes)
            assertEquals(label, account.chaincode, decoded.chaincode)
        }
    }

    @Test
    fun aKeyWhoseOriginNamesOnlyItsMasterIsNotTakenForTheMaster() {
        val master = signer.origin("m/84'/0'/0'").sourceFingerprint
        val payload = scan(signer.record("m/84'/0'/0'", origin = CryptoKeypath(emptyList(), master, 3)).toUR())
        assertTrue("$payload", payload is ScannedPayload.Invalid)
    }

    private companion object {
        /** The report's wallet as Sparrow writes it. The checksum was computed outside the app. */
        const val SPARROW_DESCRIPTOR =
            "wsh(sortedmulti(2," +
                "[73c5da0a/48h/0h/0h/2h]xpub6DkFAXWQ2dHxq2vatrt9qyA3bXYU4ToWQwCHbf5XB2mSTexcHZCeKS1VZYcPoB" +
                "d5X8yVcbXFHJR9R8UCVpt82VX1VhR28mCyxUFL4r6KFrf/<0;1>/*," +
                "[5436d724/48h/0h/0h/2h]xpub6E79FaRWLSJCAgA2jDHRvyrWKwT6aSmR685zptzyYPvmUd44omcxZ1NAzDtbdF" +
                "BvEADjcVbV4NzTDwQeU6oiSV9KGiMSWhjANZjbfUHkm3Y/<0;1>/*," +
                "[b4e3f5ed/48h/0h/0h/2h]xpub6EvUNn2FJ1EvJtzDBLGqky8EypxyrcqzPGtLvXrYGMvJXB1DsJnDkSK9hmrJJb" +
                "C1hXJhQxdarj4ELYX7YY5QSwVwe3PxQrkfMuXy9nFcKrg/<0;1>/*))"
        const val SPARROW_CHECKSUM = "xc43hhwr"

        /** m/84'/0'/0' of the BIP-84 test vector seed, its zpub there written as an xpub. */
        const val BIP84_ACCOUNT_XPUB =
            "xpub6CatWdiZiodmUeTDp8LT5or8nmbKNcuyvz7WyksVFkKB4RHwCD3XyuvPEbvqAQY3rAPshWcMLoP2fMFMKHPJ4ZeZXYVUhLv1VMrjPC7PW6V"
    }
}
