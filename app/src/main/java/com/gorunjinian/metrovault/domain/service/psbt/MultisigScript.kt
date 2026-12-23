package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.OP_CHECKMULTISIG
import com.gorunjinian.vaultovich.OP_PUSHDATA
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptElt

/**
 * An m-of-n multisig script: exactly `OP_m <key 1> … <key n> OP_n OP_CHECKMULTISIG`.
 *
 * Anything else between OP_m and OP_n is no multisig: OP_CHECKMULTISIG would not read n keys there,
 * and an OP_CODESEPARATOR would change what its signatures hash.
 *
 * @property required m, how many signatures it takes
 * @property keys The n keys, in the order OP_CHECKMULTISIG wants their signatures
 */
internal class MultisigScript private constructor(val required: Int, val keys: List<ByteVector>) {

    companion object {
        /** [script] read as a multisig script, or null when it is none. */
        fun of(script: List<ScriptElt>): MultisigScript? {
            if (script.lastOrNull() != OP_CHECKMULTISIG) return null
            val m = number(script.first()) ?: return null
            val n = number(script.getOrNull(script.size - 2)) ?: return null
            if (m !in 1..n || n > 16 || script.size != n + 3) return null
            return MultisigScript(m, script.subList(1, n + 1).map { (it as? OP_PUSHDATA)?.data ?: return null })
        }

        /** The number an `OP_0` to `OP_16` pushes, or null for any other element. */
        private fun number(op: ScriptElt?): Int? =
            op?.takeIf { Script.isSimpleValue(it) }?.let { Script.simpleValue(it).toInt() }
    }
}
