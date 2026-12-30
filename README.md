# MetroVault

<p align="center">
  <img src="fastlane/metadata/android/en-US/images/featureGraphic.png" alt="MetroVault" width="100%">
</p>

<p align="center">
  <strong>Turn your Android phone into a secure Bitcoin hardware wallet and signing device</strong>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Platform-Android-green.svg" alt="Platform">
  <img src="https://img.shields.io/badge/API-26%2B-brightgreen.svg" alt="API">
  <img src="https://img.shields.io/badge/Language-Kotlin-purple.svg" alt="Kotlin">
  <img src="https://img.shields.io/badge/UI-Jetpack%20Compose-blue.svg" alt="Compose">
  <img src="https://img.shields.io/f-droid/v/com.gorunjinian.metrovault.svg" alt="F-Droid Version">
</p>

<p align="center">
  <a href="https://f-droid.org/packages/com.gorunjinian.metrovault/"><img src="https://fdroid.gitlab.io/artwork/badge/get-it-on.png" alt="Get it on F-Droid" height="80"></a>
  <a href="https://www.openapk.net/metrovault/com.gorunjinian.metrovault/"><img src="https://www.openapk.net/images/openapk-badge.png" alt="Get it on OpenAPK" height="80"></a>
  <a href="https://github.com/gorunjinian/MetroVault/releases"><img src="https://raw.githubusercontent.com/machiav3lli/oandbackupx/034b226cea5c1b30eb4f6a6f313e4dadcbb0ece4/badge_github.png" alt="Get it on GitHub" height="80"></a>
</p>

<p align="center">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/1.png" alt="Screenshot 1" width="200">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/2.png" alt="Screenshot 2" width="200">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/3.png" alt="Screenshot 3" width="200">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/4.png" alt="Screenshot 4" width="200">
</p>

<p align="center">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/5.png" alt="Screenshot 5" width="200">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/6.png" alt="Screenshot 6" width="200">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/7.png" alt="Screenshot 7" width="200">
</p>

---

**MetroVault** turns an Android phone into an offline Bitcoin signing device: a cold-storage hardware wallet for single-sig and multisig wallets. Your keys stay on a phone that never goes online, and it signs for watch-only wallets on your online devices (Sparrow, BlueWallet, Electrum and others) through QR codes, or through PSBT files if you turn the feature on. It's built on [vaultovich](https://github.com/gorunjinian/vaultovich), MetroVault's own auditable Kotlin Bitcoin library.

- 💰 **Free**: any Android phone becomes a hardware wallet
- 🔒 **Secure**: air-gapped, with AES-256 encryption and hardware-backed keys
- 🔨 **Open source**: every line can be audited

## ✨ Features

### 🛡️ Security First
| Feature | Description |
|---------|-------------|
| **Air-Gapped Operation** | No internet permission at all: everything moves by QR code, or by PSBT files if you turn the feature on. Made for a phone kept in airplane mode |
| **Dual-Layer Encryption** | AES-256-GCM with PBKDF2 (600k iterations) + Android Keystore |
| **Biometric Authentication** | Hardware-backed fingerprint (or strong face) unlock with crypto binding |
| **Plausible Deniability** | Separate main and decoy wallets behind different passwords. Everything is in one encrypted file of a fixed size, and every password check takes the same time, so neither the file nor timing gives the setup away ([limits](./docs/SECURITY.md#what-the-files-reveal)) |
| **Duress Unlock** | Optional password or fingerprint that wipes all app data at unlock and opens a throwaway wallet so the screen looks normal |
| **Brute-Force Protection** | Growing delays between attempts and a 24-hour lockout after 20; changing the device clock can't skip it |
| **Automatic Wipe** | Optional: wipe all app data after 4 failed unlock attempts |
| **Clipboard Auto-Clear** | Sensitive values copied to the clipboard are cleared after 20 seconds |

### 📷 Scan Everything
One **Scan** button, on Home and inside every wallet, reads any QR code MetroVault understands and opens the right screen for the right wallet. There's no need to pick "Sign PSBT" or "Import Multisig" first.

| You scan | MetroVault |
|----------|------------|
| **PSBT** | Opens the wallet whose keys appear in it (by fingerprint), or asks which one, then goes to review and sign |
| **Message signing request** (Sparrow `signmessage`, Coinkite JSON, BIP-322 message PSBT) | Opens Sign Message with the request filled in |
| **Signed message or signature** | Opens Verify Message, no wallet needed |
| **Address** (bare or `bitcoin:` URI) | Checks whether it belongs to your wallet |
| **Multisig setup** (descriptor, BSMS, ColdCard setup file) | Opens Import Multisig |
| **Seed** (SeedQR, CompactSeedQR, `ur:crypto-bip39`, plain words) | From Home: import it, or open it for this session only. Warns you if it's already one of your wallets |
| **Extended public key or descriptor** | Checks whether it comes from your wallet's seed and flags what would make a watch-only wallet built from it disagree (network, address type, path). With no wallet to check against, shows its details and first addresses |
| **Raw transaction** | Decodes it read-only (inputs, outputs, size, RBF, lock time), marking your receive and change outputs inside a wallet |
| **Anything else** | Shows the text exactly as read |

It reads single codes and animated BC-UR (v1/v2), BBQr and `p1/n` codes, and works with no wallet at all: verify signatures, inspect keys and transactions, or import a seed. What a code is gets decided from its content alone: a seed is never taken as an address or a message, and a plain-text QR is never mistaken for a CompactSeedQR seed. Scanned data stays in memory only and is dropped when the app locks.

### 💼 Wallet Management
- **Address Types**: Taproot (`bc1p…`), Native SegWit (`bc1q…`), Nested SegWit (`3…`), Legacy (`1…`) and Silent Payments (`sp1q…`). Switch a single-seed wallet's type, or between mainnet and testnet4, without re-importing the seed
- **Silent Payments (BIP-352)**: dedicated SP wallets, sending to `sp1q…` from any single-sig wallet, which signs alone and spends only its own coins (the derived `bc1p…` output is shown for review), and spending received SP outputs (BIP-374). Only the scan key is exported to the watching wallet; the spend key never leaves the phone
- **Passphrase Support**: optional BIP-39 passphrase, saved on the phone or kept for the session only; a Home shortcut applies a session passphrase to an existing wallet
- **Seed Tools**: add your own entropy with dice rolls or coin flips; checksum calculator and validator
- **BIP-85**: derive child seeds (12/24 words) and passwords from your master seed
- **Key Export**: the xpub for watch-only wallets, and the xprv if you need it

### 📝 Transaction Signing
- **PSBT Workflow** (BIP-174 + BIP-370 v2): review and sign single-sig and multisig transactions, and finalize fully signed ones for broadcast
- **Fee-Attack Protection**: multi-input SegWit v0 PSBTs must include their previous transactions (blocking the BIP-143 fee attack), with a "Sign Anyway" override for coordinators that leave them out. A silent payment has no override: its outputs are worked out from every input's script, so each must be proven
- **Network Check**: the review always says mainnet or testnet, and a PSBT made for the network your wallet isn't set to is never signed: MetroVault says so and offers to switch the wallet ([how it decides](./docs/SECURITY.md#mainnet-and-testnet-transactions))
- **Output Ownership Check**: change and self-transfer outputs are proven to be yours before you sign; an output whose derivation data claims your wallet but pays elsewhere is flagged **NOT YOURS** (multisig signing is refused). A silent payment always counts as sent, and is refused if the PSBT gives it a script other than the one derived for its recipient
- **Address Verification**: confirm receive and change addresses on the trusted screen
- **Animated QR Output**: signed PSBTs, descriptors and account exports too large for one code are shown as animated BC-UR (v1/v2) or BBQr
- **PSBT Files** (optional, off by default): open a PSBT from a microSD card, a USB drive or the phone's storage, and save the signed PSBT or finalized transaction back, through Android's own file picker with no extra permission. Handy when a transaction is too large for QR codes ([how it's kept safe](./docs/SECURITY.md#psbt-files))

### 🔗 Multisig & Descriptors
- **Multisig Wallets**: import and sign for 2-of-3, 3-of-5 and other collaborative custody setups, with keys saved on the phone or with cosigners kept off it on SeedQR cards, scanned only when they sign
- **Setup Import**: by QR (BC-UR v2, BBQr) or text: `sortedmulti()` and unsorted `multi()` descriptors, BSMS and ColdCard multisig setup files, with BIP-380 checksum validation
- **Cosigner Export**: your signer info as a BIP-48 key expression (`[fingerprint/48h/…]xpub`), for `m/48'/0'/0'/2'` or `m/48'/0'/0'/1'`
- **Coordinator Export**: account keys for Nunchuk, or as Coldcard/Sparrow JSON, across multiple accounts, as an animated QR

### 📖 Signing & Verifying Messages
- **Sign**: Electrum, BIP-137 or BIP-322 format, including Sparrow `signmessage` QR requests and BIP-322 message PSBTs; signatures can be shown as QR codes
- **Read Before Signing**: a scanned request's address and message are shown in full, with hidden characters and blank space marked (`[U+202E]`, `[2 spaces]`), and a request for a key outside the open wallet needs an extra confirmation
- **Verify**: any signature and message, with the format detected automatically

## 🔄 How It Works

```
┌──────────────────┐          QR Code          ┌──────────────────┐
│   ONLINE DEVICE  │◄─────────────────────────►│  METROVAULT      │
│   (Watch-Only)   │                           │  (Air-Gapped)    │
├──────────────────┤                           ├──────────────────┤
│ • Create PSBT    │  ──── Unsigned PSBT ───►  │ • Verify details │
│ • Broadcast TX   │  ◄──── Signed PSBT ────   │ • Sign with key  │
│ • View balance   │                           │ • Never online   │
└──────────────────┘                           └──────────────────┘
```

1. **Setup**: Import your XPUB from MetroVault to create a watch-only wallet on your online device
2. **Receive**: Generate addresses on either device (they'll match!)
3. **Send**: Create unsigned transaction (PSBT) on online device → Display as QR
4. **Sign**: Tap Scan on MetroVault and scan the QR (it opens the right wallet) → Verify → Sign → Display signed PSBT QR
5. **Broadcast**: Scan signed QR on online device → Broadcast to network

> **Prefer files?** Turn on **PSBT files** in Settings → Advanced. Tap **Open file** on the unlock screen to pick the PSBT, unlock, review and sign, then tap **Save to File**. The [Device Setup Guide](./docs/DEVICE_SETUP.md#moving-psbts-by-file-optional) walks through it.

## 🛠️ Tech Stack

| Category | Technology |
|----------|------------|
| **UI Framework** | Jetpack Compose (Material 3) |
| **Architecture** | MVVM with Clean Architecture |
| **Cryptography** | [vaultovich](https://github.com/gorunjinian/vaultovich) — Kotlin Bitcoin library (BIP-32, BIP-39, BIP-48, BIP-137, BIP-174, BIP-322, BIP-340/341/342, BIP-352, BIP-370, BIP-371, BIP-374, BIP-380) + secp256k1-kmp JNI binding |
| **Storage** | One AES-256-GCM encrypted file under an Android Keystore key, with no storage library |
| **QR Codes** | ZXing + [bcur-kotlin](https://github.com/gorunjinian/bcur-kotlin) & [bbqr-kotlin](https://github.com/gorunjinian/bbqr-kotlin) (Kotlin ports for BC-UR and BBQr animated multi-frame QR) |
| **Biometrics** | AndroidX Biometric Library (BIOMETRIC_STRONG) |
| **Min SDK** | Android 8.0 (API 26) |

### 🔑 Bitcoin Library: vaultovich

All Bitcoin primitives (key derivation, addresses, transaction and PSBT parsing, ECDSA and Schnorr signing, descriptors, MuSig2 and silent payments) live in **[vaultovich](https://github.com/gorunjinian/vaultovich)**, a fork of [ACINQ's bitcoin-kmp](https://github.com/ACINQ/bitcoin-kmp) that I maintain. It was extracted from this repository so it can be audited, tested and versioned on its own, and MetroVault consumes it from Maven Central as `com.gorunjinian:vaultovich`. It is pure Kotlin/JVM with no networking, no persistence and no Android dependencies: it parses, derives, signs and serializes, nothing else. The only native code involved is the `secp256k1-kmp` JNI binding that MetroVault supplies for Android.

## 🚀 Installation

### Option 1: F-Droid

MetroVault is on [F-Droid](https://f-droid.org/packages/com.gorunjinian.metrovault/) with **reproducible builds**: F-Droid rebuilds the app from this source, verifies it byte for byte against the release, and publishes it signed with the developer's key.

### Option 2: GitHub or OpenAPK

Pre-built, signed APKs are on the [Releases](https://github.com/gorunjinian/MetroVault/releases) page and mirrored on [OpenAPK](https://www.openapk.net/metrovault/com.gorunjinian.metrovault/).

> ⚠️ **Only install an APK you can trust.** Whichever source it comes from, check that it matches the official build:
> - **Package ID:** `com.gorunjinian.metrovault`
> - **Signing certificate SHA-256:** `1245554ceb17cea21e9912af7bf60d38d716f5884d4b3664e5338462cc76fd03`

### Option 3: Build from Source

**Prerequisites:** Android Studio 2026.1 or newer (the build uses AGP 9.3), JDK 21 or newer to run Gradle (Gradle uses the one in `JAVA_HOME` or on the `PATH` and never downloads one; Android Studio brings its own; the app itself targets Java 17), and an Android device (API 26+).

```bash
git clone https://github.com/gorunjinian/MetroVault.git
cd MetroVault

# Debug build (no signing key needed)
./gradlew assembleDebug

# Release build (needs a signing key in keystore.properties or environment variables, see app/build.gradle.kts)
./gradlew assembleRelease
```

The APK lands in `app/build/outputs/apk/`.

### Recommended Device Setup

Use a dedicated phone: factory-reset it, remove the SIM, skip the Google account, keep airplane mode on, and turn off Wi-Fi, Bluetooth, NFC, mobile data and USB debugging.

**📱 New to this?** The **[Device Setup Guide](./docs/DEVICE_SETUP.md)** walks through every step, from factory reset to your first wallet, including how to verify and sideload the APK onto a phone that never goes online. Optionally, run [android-debloater](https://github.com/gorunjinian/android-debloater) first: a companion script that uses `adb` to remove bloatware and pre-installed network-reaching apps (turn USB debugging off afterward).

## 📖 Documentation

| Document | Description |
|----------|-------------|
| [DEVICE_SETUP.md](./docs/DEVICE_SETUP.md) | Step-by-step tutorial for preparing a dedicated air-gapped device |
| [SECURITY.md](./docs/SECURITY.md) | Complete security architecture and encryption model |
| [SEED_GENERATION.md](./docs/SEED_GENERATION.md) | How wallets are generated, stored, and used |
| [FDROID_BUILD.md](./docs/FDROID_BUILD.md) | How the F-Droid release is built, including secp256k1 from source and the reproducible-build setup |
| [ADDRESSES.md](./docs/ADDRESSES.md) | Canonical donation addresses, to check against [metrovault.app/donate](https://metrovault.app/donate/) |

## 🤝 Contributing

Contributions are welcome. Open a GitHub issue for bugs (with steps to reproduce) or feature proposals, or send a pull request. For security issues, see [SECURITY.md](./docs/SECURITY.md#security-reporting) for responsible disclosure.

## 🧡 Support the Project

Support the project via [metrovault.app/donate](https://metrovault.app/donate/).

## 📄 License

MetroVault is free software, licensed under the **GNU General Public License v3.0 or later** (`GPL-3.0-or-later`). You are free to use, study, share, and modify it; any distributed derivative must remain free software under the same license. See [LICENSE.txt](./LICENSE.txt) for the full text.

The companion libraries are separate works under their own licenses: the Bitcoin library [vaultovich](https://github.com/gorunjinian/vaultovich) is Apache License 2.0 (as is the upstream bitcoin-kmp it forks), and the QR libraries [bbqr-kotlin](https://github.com/gorunjinian/bbqr-kotlin) and [bcur-kotlin](https://github.com/gorunjinian/bcur-kotlin) are MIT License.

## 🙏 Acknowledgments

- [Bitcoin](https://bitcoin.org) - The protocol that makes this all possible
- [ACINQ](https://github.com/ACINQ) - For bitcoin-kmp and the secp256k1-kmp bindings that vaultovich builds on
- [Jetpack Compose](https://developer.android.com/jetpack/compose) - Modern Android UI toolkit
- [ZXing](https://github.com/zxing/zxing) - QR code generation and scanning
- [Reorderable](https://github.com/Calvin-LL/Reorderable) by Calvin Liang (Apache License 2.0) - The wallet list's drag-to-reorder is adapted from it
- The open-source Bitcoin community for BIP standards

---

## ⚠️ Disclaimer

**MetroVault has been through code reviews and security audits by different individuals and groups, but:**

- **You are responsible for your own keys** - ensure proper mnemonic backups
- Always verify addresses on the device screen
- Test with small amounts first
- Review the code yourself or have it audited before trusting with significant funds. MetroVault's entire dependency stack on open-source.

---

<p align="center">
  Made with ❤️ for Bitcoin by Gorun Jinian
</p>
