package com.gorunjinian.metrovault.domain.service.multisig

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.Result
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.Bitcoin
import com.gorunjinian.vaultovich.Block
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.utils.Either

object BSMS {

    private const val TAG = "BSMS"

    // BIP-0129 Constants
    const val VERSION = "BSMS 1.0"
    const val NO_PATH_RESTRICTIONS = "No path restrictions"
    const val LINE_SEPARATOR = "\n"  // LF per BIP-0129 spec

    // Standard path restrictions for receive/change
    const val STANDARD_PATH_RESTRICTIONS = "/0/*,/1/*"

    /**
     * BSMS Descriptor Record data class.
     * Represents the 4-line unencrypted descriptor record format.
     */
    data class DescriptorRecord(
        val version: String,
        val descriptor: String,
        val pathRestrictions: String,
        val firstAddress: String
    ) {
        /**
         * Format as BSMS string (4 lines, LF separated).
         */
        fun format(): String = buildString {
            append(version)
            append(LINE_SEPARATOR)
            append(descriptor)
            append(LINE_SEPARATOR)
            append(pathRestrictions)
            append(LINE_SEPARATOR)
            append(firstAddress)
        }
    }

    /**
     * Result of parsing a BSMS format string.
     * Uses Result<DescriptorRecord, String> for success with DescriptorRecord and failure with String error message.
     */

    /**
     * Result of BSMS data extraction (intermediate step before full parsing).
     * Used when we just need the descriptor and optional metadata.
     */
    data class ExtractedData(
        val descriptor: String,
        val pathRestrictions: String? = null,
        val verificationAddress: String? = null,
        val isBsmsFormat: Boolean = false,
        /** A BSMS record's first line. */
        val version: String? = null,
        /** Lines a BSMS record has after its first address, which BIP-129 doesn't define. */
        val extraLines: Int = 0
    )

    // ==================== Parsing Functions ====================

    /** Whether [input] opens with a BSMS header line. */
    fun isBsms(input: String): Boolean = input.trimStart().startsWith("BSMS", ignoreCase = true)

    /**
     * Extract BSMS data from input string.
     * This is a more lenient version that extracts what it can find.
     * Used during import when we need the descriptor but validation happens later.
     *
     * @param input The input string (BSMS format or plain descriptor)
     * @return ExtractedData with whatever was found
     */
    fun extractFromInput(input: String): ExtractedData {
        val trimmed = input.trim()
        val lines = trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() }

        // BIP-129 descriptor record: the version, the descriptor or descriptor template, the
        // path restrictions and the wallet's first address, one per line and in that order. Each
        // is read by its place, so a line that isn't what its place calls for is refused later,
        // not skipped.
        if (isBsms(trimmed)) {
            AppLog.d(TAG) { "Detected BSMS format" }
            val record = lines.filterNot { it.startsWith("#") }
            return ExtractedData(
                descriptor = record.getOrElse(1) { "" },
                pathRestrictions = record.getOrNull(2),
                verificationAddress = record.getOrNull(3),
                isBsmsFormat = true,
                version = record.first(),
                extraLines = (record.size - 4).coerceAtLeast(0)
            )
        }

        // Handle plain descriptor format (with optional comments)
        for (line in lines) {
            if (line.startsWith("#")) continue
            if (isDescriptorLine(line)) {
                return ExtractedData(
                    descriptor = line,
                    isBsmsFormat = false
                )
            }
        }

        // Fallback: return input as-is
        return ExtractedData(
            descriptor = trimmed,
            isBsmsFormat = false
        )
    }

    // ==================== Checking a record ====================

    /**
     * Why a BSMS record can't be imported as it is written, before its descriptor is read, or
     * null. BIP-129 has the signer check that it supports the version and the path restrictions.
     */
    fun recordError(record: ExtractedData): String? {
        if (record.version != VERSION) {
            return "This BSMS record isn't version 1.0. MetroVault reads $VERSION records."
        }
        if (record.descriptor.isEmpty()) return "This BSMS record has no descriptor."
        if (record.extraLines > 0) {
            return "This BSMS record has more lines than BIP-129 defines: a version, a descriptor, " +
                "path restrictions and a first address."
        }
        val restrictions = record.pathRestrictions
            ?: return "This BSMS record has no path restrictions line."
        // Path restrictions say what a descriptor template's keys (ending in /**) expand to.
        // MetroVault derives receive addresses at /0/* and change at /1/* only, so those are the
        // restrictions it can honour. A template needs restrictions; "No path restrictions" goes
        // with a descriptor written out in full, which is then used as it is (BIP-129).
        val isTemplate = record.descriptor.contains("/**")
        if (restrictions.equals(NO_PATH_RESTRICTIONS, ignoreCase = true)) {
            return if (isTemplate) {
                "This BSMS record's descriptor is a template (/**) but it has no path restrictions, " +
                    "so it doesn't say which addresses the wallet uses."
            } else {
                null
            }
        }
        if (restrictions.split(',').map { it.trim() } != STANDARD_PATHS) {
            return "This BSMS record restricts the wallet to other paths than /0/*,/1/*. MetroVault " +
                "derives receive addresses at /0/* and change at /1/* only, so its addresses " +
                "wouldn't match the other signers'."
        }
        return null
    }

    /**
     * Why a BSMS record's first address doesn't confirm [config], or null when it does. BIP-129
     * makes the address mandatory: it is how the signers confirm they were all given the same
     * wallet. A bech32 address is compared without regard to case (BIP-173 allows one case
     * throughout, and QR codes often carry it in upper case); a Base58 address exactly. The
     * message names only the derived address: the record's own text isn't repeated to the user.
     */
    fun firstAddressError(record: ExtractedData, config: MultisigConfig): String? {
        val written = record.verificationAddress
            ?: return "This BSMS record has no first address. BIP-129 requires it, so every " +
                "signer can confirm it was given the same wallet."
        val derived = when (
            val result = MultisigAddressService().generateMultisigAddress(config, 0, isChange = false, config.isTestnet())
        ) {
            is Result.Success -> result.value.address
            is Result.Error -> return "The wallet's first address couldn't be derived to check this BSMS record."
        }
        if (sameAddress(written, derived, config.isTestnet())) return null
        AppLog.w(TAG) { "BSMS first address does not match the descriptor" }
        return "The first address in this BSMS record isn't this wallet's first address, " +
            "$derived. The coordinator may have given each signer a different wallet. Don't " +
            "import it; check the setup with your coordinator."
    }

    private fun sameAddress(written: String, derived: String, isTestnet: Boolean): Boolean {
        val lower = written.lowercase()
        val isBech32 = BECH32_PREFIXES.any { lower.startsWith(it) }
        if (!isBech32) return written == derived
        if (written != lower && written != written.uppercase()) return false
        if (lower.startsWith(REGTEST_PREFIX)) {
            // The wallet writes its test-network addresses as tb1; a regtest record's bcrt1
            // address is the same output script under regtest's prefix
            return isTestnet && sameRegtestScript(lower, derived)
        }
        return lower == derived.lowercase()
    }

    private fun sameRegtestScript(regtestAddress: String, derived: String): Boolean {
        val written = Bitcoin.addressToPublicKeyScript(Block.RegtestGenesisBlock.hash, regtestAddress)
        val ours = Bitcoin.addressToPublicKeyScript(BitcoinUtils.getChainHash(true), derived)
        return written is Either.Right && ours is Either.Right &&
            Script.write(written.value).contentEquals(Script.write(ours.value))
    }

    private val STANDARD_PATHS = listOf("/0/*", "/1/*")
    private const val REGTEST_PREFIX = "bcrt1"
    private val BECH32_PREFIXES = listOf("bc1", "tb1", REGTEST_PREFIX)

    // ==================== Formatting Functions ====================

    /**
     * Create a BSMS Descriptor Record from a descriptor and first address.
     * Automatically extracts path restrictions from the descriptor template.
     *
     * @param descriptor The output descriptor (with or without checksum)
     * @param firstAddress The first receive address for verification
     * @return DescriptorRecord ready for export
     */
    fun createDescriptorRecord(descriptor: String, firstAddress: String): DescriptorRecord {
        // Remove checksum if present
        val cleanDescriptor = removeChecksum(descriptor)

        // Extract path restrictions from descriptor template
        val pathRestrictions = extractPathRestrictions(cleanDescriptor)

        return DescriptorRecord(
            version = VERSION,
            descriptor = cleanDescriptor,
            pathRestrictions = pathRestrictions,
            firstAddress = firstAddress
        )
    }

    /**
     * Format a descriptor as BSMS string.
     * Convenience function that creates and formats a DescriptorRecord.
     *
     * @param descriptor The output descriptor
     * @param firstAddress The first receive address
     * @return BSMS formatted string
     */
    fun formatDescriptor(descriptor: String, firstAddress: String): String {
        return createDescriptorRecord(descriptor, firstAddress).format()
    }

    fun extractPathRestrictions(descriptor: String): String {
        // Look for multipath wildcard pattern: /<0;1>/* or /<0;1;2>/*
        val multipathPattern = Regex("""/<(\d+(?:;\d+)*)>/\*""")
        val multipathMatch = multipathPattern.find(descriptor)

        if (multipathMatch != null) {
            val indices = multipathMatch.groupValues[1].split(";")
            val paths = indices.map { "/$it/*" }
            return paths.joinToString(",")
        }

        // Look for simple wildcard: /* or /<num>/*
        val simpleWildcardPattern = Regex("""/(\d+)?\*""")
        if (simpleWildcardPattern.containsMatchIn(descriptor)) {
            // Descriptor has wildcards, assume standard paths
            return STANDARD_PATH_RESTRICTIONS
        }

        // No wildcards found - might be a concrete descriptor
        // Check if descriptor contains any derivation paths at all
        if (descriptor.contains("/") && !descriptor.contains("*")) {
            // Has paths but no wildcards - this is a single-address descriptor
            return NO_PATH_RESTRICTIONS
        }

        // Default: assume standard paths for templates
        return STANDARD_PATH_RESTRICTIONS
    }

    /**
     * Check if a string looks like a descriptor line.
     */
    private fun isDescriptorLine(line: String): Boolean {
        val lower = line.lowercase()
        return lower.startsWith("wsh(") ||
               lower.startsWith("sh(") ||
               lower.startsWith("wpkh(") ||
               lower.startsWith("pkh(") ||
               lower.startsWith("tr(")
    }

    /**
     * Remove checksum from descriptor if present.
     * Checksums appear after # at the end: wsh(...)#checksum
     */
    fun removeChecksum(descriptor: String): String {
        return descriptor.substringBeforeLast("#").trim()
    }

    /**
     * Compute the canonical BIP-380 descriptor checksum (the 8-char `#xxxxxxxx` suffix).
     *
     * Any existing checksum is stripped first so the result is stable regardless of whether the
     * stored descriptor already carries one. Returns "" if the descriptor contains characters
     * outside the BIP-380 input charset.
     */
    fun descriptorChecksum(descriptor: String): String =
        runCatching { com.gorunjinian.vaultovich.Descriptor.checksum(removeChecksum(descriptor)) }
            .getOrDefault("")
}
