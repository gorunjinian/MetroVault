# Security Model

MetroVault is designed as a secure offline Bitcoin signing device. This document provides a detailed explanation of the security architecture, encryption model, and protective measures implemented throughout the application.

## Security Overview

MetroVault employs a **defense-in-depth** strategy with multiple layers of protection:

1. **Physical Layer**: Air-gapped operation (no network connectivity)
2. **Authentication Layer**: Password + optional biometric authentication
3. **Encryption Layer**: Dual-layer encryption (session key + Android Keystore)
4. **Application Layer**: Screenshot protection, clipboard clearing, autofill prevention
5. **Rate Limiting Layer**: Exponential backoff against brute force attacks

### Security Principles

- **Zero Network Access**: The app is designed to operate on a device with airplane mode enabled and all radios disabled
- **Keys Never Leave Device**: Private keys and mnemonics never touch any network interface
- **Memory Wiping**: Sensitive keys are wiped from RAM on logout
- **Minimal Attack Surface**: Focused functionality reduces potential vulnerabilities
- **Files Only When Asked**: PSBT files are off by default and go through Android's own file picker, with no extra permission ([PSBT Files](#psbt-files))

---

## Authentication System

### Password-Based Authentication

When you set up MetroVault, you create a master password. This password:

1. **Is never stored** - only a one-way verifier is stored
2. **Derives the encryption key** - used to encrypt/decrypt wallet data
3. **Cannot be recovered** - there is no "forgot password" functionality by design

#### Password Record Storage

```
Format: salt:verifier:iterations:version (salt and verifier Base64 encoded)

Components:
- Salt:       256-bit random value (cryptographically secure)
- Verifier:   256-bit HKDF-SHA256(masterKey, "password-verification")
- Iterations: PBKDF2 count used for THIS record (600,000 for new records)
- Version:    record format version (2 = verifier format)
```

**Domain separation (important):** The stored verifier is derived from the
PBKDF2 master key through a one-way HKDF step with a dedicated context string.
The wallet encryption key is derived from the same master key with a
*different* context string ("wallet-encryption") and exists only in RAM. An
attacker who reads the stored verifier therefore cannot compute the wallet
encryption key — password verification and data encryption are cryptographically
separated.

**Legacy records:** Versions prior to the verifier format stored the raw PBKDF2
output (which doubled as the master key) in a 3-part `salt:hash:iterations`
record, with 210,000 iterations. Such records are still accepted. The first
unlock with the password replaces the record by one in the verifier format with a
new salt and the current iteration count, and encrypts the vault's data under the
new key, all in the same write. If the vault has seeds but none of them can be
decrypted, its key stays, and with it the salt and the iteration count: only the
record's format changes, so that it no longer holds the key. Changing the decoy
password from the main vault left the decoy vault's seeds like that up to v3.8.7.

**Unused records:** The storage always holds three records, for the main, decoy and
duress passwords. The record of a password that isn't set is made of random bytes
and has the same form as a real one. Only the main vault says which are real, and
it can be read with the main password only.

### Password Verification Flow

```
┌─────────────────────────────────────────────────────────────────┐
│                     Password Entry                              │
└─────────────────────────────────────────────────────────────────┘
                              │
                              ▼
┌─────────────────────────────────────────────────────────────────┐
│              PBKDF2 Key Derivation (intentionally slow)         │
│   • Algorithm: PBKDF2-HMAC-SHA256                               │
│   • Iterations: from each stored record (600,000 for new)       │
│   • Output: one 256-bit master key per record                   │
│   • Runs against all three records (main, decoy, duress) in     │
│     parallel on every attempt, locked out or not. A missing     │
│     record costs a derivation against a random salt, and a      │
│     record with fewer iterations a throwaway top-up             │
└─────────────────────────────────────────────────────────────────┘
                              │
                              ▼
┌─────────────────────────────────────────────────────────────────┐
│           Verifier Derivation + Constant-Time Comparison        │
│   • Verifier = HKDF(masterKey, "password-verification")         │
│   • Compared with stored verifier via MessageDigest.isEqual()   │
│     to prevent timing attacks                                   │
└─────────────────────────────────────────────────────────────────┘
                              │
                              ▼
┌─────────────────────────────────────────────────────────────────┐
│          Lockout Check (LoginAttemptManager) + Precedence       │
│   • Locked out: only the duress password is acted on; any       │
│     other password gets the remaining lockout time              │
│   • Otherwise: main, then decoy, then duress                    │
│   • A typed duress password wipes all data and opens a duress   │
│     session (see Duress Password below)                         │
└─────────────────────────────────────────────────────────────────┘
                              │
              ┌───────────────┴───────────────┐
              ▼                               ▼
        ┌───────────┐                   ┌───────────┐
        │  SUCCESS  │                   │  FAILURE  │
        └───────────┘                   └───────────┘
              │                               │
              ▼                               ▼
┌─────────────────────────────┐   ┌─────────────────────────────┐
│  Session initialized from   │   │  Record Failed Attempt      │
│  the already-derived master │   │  Apply exponential backoff  │
│  key (no second PBKDF2 run) │   │  (skipped for biometric-    │
│  Reset counter (main only)  │   │   originated attempts)      │
│  Upgrade legacy record      │   └─────────────────────────────┘
└─────────────────────────────┘
```

---

## Encryption Architecture

MetroVault uses a **dual-layer encryption** model to protect sensitive wallet data:

### Layer 1: Session-Based Encryption (Application Level)

#### Key Derivation

```
┌─────────────────────────────────────────────────────────────────┐
│                    Master Key Derivation                        │
├─────────────────────────────────────────────────────────────────┤
│  Input:      User Password + Stored Salt                        │
│  Algorithm:  PBKDF2-HMAC-SHA256                                 │
│  Iterations: from stored record (600,000 for new records)       │
│  Output:     256-bit Master Key (RAM only, never stored)        │
│  Timing:     intentionally slow (hundreds of ms)                │
└─────────────────────────────────────────────────────────────────┘
                              │
              ┌───────────────┴───────────────┐
              ▼                               ▼
┌─────────────────────────────┐ ┌─────────────────────────────────┐
│  Password Verifier          │ │  Wallet Encryption Key          │
├─────────────────────────────┤ ├─────────────────────────────────┤
│  HKDF-SHA256 with context   │ │  HKDF-SHA256 with context       │
│  "password-verification"    │ │  "wallet-encryption"            │
│  → 256-bit verifier         │ │  → 256-bit encryption key       │
│  STORED ON DISK             │ │  RAM ONLY, wiped on logout      │
│  (one-way: cannot yield the │ │  Timing: <1ms                   │
│   encryption key)           │ │                                 │
└─────────────────────────────┘ └─────────────────────────────────┘
```

#### HKDF Implementation Details

The HKDF (HMAC-based Key Derivation Function) follows RFC 5869:

```
Extract Phase:
  PRK = HMAC-SHA256(salt=zeros[32], IKM=masterKey)

Expand Phase:
  OKM = HMAC-SHA256(PRK, info || 0x01)

Where:
  - PRK: Pseudo-Random Key (intermediate value)
  - IKM: Input Key Material (master key from PBKDF2)
  - OKM: Output Key Material (derived key)
  - info: Context string — "wallet-encryption" for the data encryption
    key (RAM only), "password-verification" for the stored verifier
```

The two context strings give domain-separated outputs: the stored verifier
and the encryption key are independent HKDF outputs of the same master key,
so possession of one reveals nothing about the other.

#### Data Encryption

All wallet secrets are encrypted using **AES-256-GCM**:

```
┌─────────────────────────────────────────────────────────────────┐
│                    AES-256-GCM Encryption                       │
├─────────────────────────────────────────────────────────────────┤
│  Algorithm:     AES-256-GCM (Galois/Counter Mode)               │
│  Key Size:      256 bits                                        │
│  IV Size:       96 bits (12 bytes, randomly generated)          │
│  Auth Tag:      128 bits                                        │
│                                                                 │
│  Encrypted Format: [IV (12 bytes)] + [Ciphertext] + [Auth Tag]  │
└─────────────────────────────────────────────────────────────────┘
```

**Security Properties of GCM:**
- **Confidentiality**: Data cannot be read without the key
- **Authenticity**: Any tampering is detected (via auth tag)
- **No Padding Oracle**: Block cipher modes like CBC are not used

### Layer 2: Storage File under a Keystore Key (Platform Level)

Both vaults (wallets, keys, password records) and the settings are stored in one
encrypted file, `no_backup/storage.bin` (`AppStorage`). That includes the biometric
slot (see [What the Stored Slot Reveals](#what-the-stored-slot-reveals)). Only the
rate limiter's attempt count and lockout deadlines are in a plain
SharedPreferences file of their own.

```
┌─────────────────────────────────────────────────────────────────┐
│                       storage.bin                               │
├─────────────────────────────────────────────────────────────────┤
│  Contents:          AES-256-GCM under a random data key,        │
│                     padded to 256 KB, or twice that, and so on  │
│  Data key:          AES-256-GCM under an Android Keystore key   │
│                     (hardware-backed where the device has it)   │
│                                                                 │
│  Benefits:                                                      │
│  • The Keystore key never leaves the Keystore; with hardware    │
│    backing it can't be extracted, so a copy of the file         │
│    taken off the device can't be decrypted                      │
│  • On the device, code running as the app (or as root) can      │
│    still use the key, which is why both vaults also carry       │
│    Layer 1                                                      │
└─────────────────────────────────────────────────────────────────┘
```

- **Platform APIs only**: the Android Keystore and `javax.crypto`. No library
  stands between the app and its storage
- **Saves are whole**: every save writes a complete new file, waits until it is
  on disk, reads it back and moves it into place in one step. A crash or a full
  disk leaves the previous file, and the app reports that the save failed
- **The Keystore key** asks for no fingerprint or screen lock, which would tie
  it to settings the user may change and could make it unusable

#### Storage That Can't Be Opened

If the Keystore doesn't give the key or the file can't be read, the app says so
and offers only to try again. It deletes nothing, and it never takes this for an
app that isn't set up yet, so neither setup nor the
[safety net](#duress-password-and-biometric-duress-wipe) can run over existing
wallets.

#### Updating from 4.1.0 or Older

Those releases used three `EncryptedSharedPreferences` files, from a library
Google has since deprecated. The first start after the update moves them to the
new file. That needs no password, since only this outer layer changes:

1. The old files are decrypted and written to the new file, which is then read
   back and compared entry by entry. If anything fails, the old files are
   untouched and the next start tries again
2. The old files are deleted at the next start, or right after the first change
   if that comes sooner. From that change on, only the new file counts: it says
   so in the clear, so even if it can't be opened the old files never replace it.
   Nor do they before that change, if they have lost something the new file holds
3. The new file can also be opened with the old Keystore key until a later start
   has shown that the new key works. The old key is then deleted

An entry the old release could no longer decrypt itself is left out. The same goes
for a decoy or settings file whose contents are damaged, so that it can't keep the
main vault from opening. A file that can't be read at all is another matter, since
that can pass: whichever file it is, the app then says that the storage can't be
opened, as it does if the main vault's file is damaged or the Keystore fails. Nothing
is imported and nothing deleted until it can. An app that has been updated can't go
back to an older release and keep its data.

Those releases encrypted only the seeds under the password (Layer 1). Everything else
gets it at the first unlock of each vault after the update, since that takes the
password ([Sealed Vaults](#sealed-vaults)).

### Dual-Layer Security Diagram

```
┌─────────────────────────────────────────────────────────────────┐
│                      A vault, main or decoy                     │
│     (wallets, their order and keys; seeds encrypted once more)  │
└─────────────────────────────────────────────────────────────────┘
                              │
                              ▼
┌─────────────────────────────────────────────────────────────────┐
│              Layer 1: Session Key Encryption                    │
│                                                                 │
│  plaintext ──► AES-256-GCM (Session Key) ──► ciphertext         │
│                                                                 │
│  Protection: Password-derived, wiped on logout                  │
└─────────────────────────────────────────────────────────────────┘
                              │
                              ▼
┌─────────────────────────────────────────────────────────────────┐
│         Layer 2: Storage file (AppStorage)                      │
│                                                                 │
│  ciphertext ──► AES-256-GCM (Keystore-wrapped key) ──► file     │
│                                                                 │
│  Protection: Hardware-backed, survives app restart              │
└─────────────────────────────────────────────────────────────────┘
                              │
                              ▼
┌─────────────────────────────────────────────────────────────────┐
│                      Device Storage                             │
│                                                                 │
│  Even if extracted, data requires:                              │
│  1. Keystore key (hardware-protected)                           │
│  2. User password (to derive session key)                       │
└─────────────────────────────────────────────────────────────────┘
```

---

## Data Storage Security

### Sealed Vaults

Each vault, main and decoy, is stored as one block (`SealedVault`): all of its
wallets, their order, its keys and its own settings, encrypted together with
AES-256-GCM under the vault's password key. The block is padded to 64 KB, then to
128 KB, and so on.

```
┌─────────────────────────────────────────────────────────────────┐
│         What storage.bin holds, inside the Keystore layer       │
├─────────────────────────────────────────────────────────────────┤
│  Main part:   password record, duress record, sealed vault      │
│  Decoy part:  password record, sealed vault                     │
│  Settings:    appearance, features, the wipe toggle, and the    │
│               biometric slot                                    │
│                                                                 │
│  The same in every setup: an unused record or vault is random   │
│  bytes of the same form and size                                │
└─────────────────────────────────────────────────────────────────┘
```

So someone who gets past the Keystore layer, with root or a forensic exploit on a
seized phone, can't read wallet names, fingerprints, addresses or multisig keys
without the vault's password. Nor can they tell whether a decoy vault or a duress
password exists, or what the fingerprint opens. What remains is guessing
passwords, each guess at the full cost of PBKDF2.

- **Which records are real** is noted in the main vault. The unlock screen doesn't
  need to know: it checks every password against all three
- **A session opens its own vault only.** With another key, or after a lock, a vault
  can't be read, and the app never takes that for an empty one. Every change
  checks this again before it writes
- **Changes are whole**: a vault is read, changed, sealed and saved in one step, and
  the sealed block is opened again before it is saved. A new wallet and its key, or a
  deleted key and the wallets that go with it, reach the disk together or not at all
- **Limits**:
  - A vault from release 4.1.0 or older is sealed when it is first opened. Until
    the decoy password is next used, the old decoy vault's wallet names and
    fingerprints, and that it exists, can still be read inside the Keystore layer
  - A decoy vault with seeds of which none can be decrypted keeps the iteration
    count of its old record (see Legacy records), which an unused record never has
  - A decoy vault that outgrows 64 KB (some 40 ordinary wallets) is larger than an
    unused one
  - Two copies of the contents from different times show which block changed. If the
    decoy block did, a decoy vault exists
  - The settings are readable. One says that a multisig wallet was once open
    (`multisig_verification_explainer_shown`), though not in which vault

### Data Separation Model

Within a vault, wallet data is split into two categories with different security
levels:

#### Metadata
```
┌─────────────────────────────────────────────────────────────────┐
│                     Wallet Metadata                             │
├─────────────────────────────────────────────────────────────────┤
│  Contents:                                                      │
│  • Wallet ID (UUID)                                             │
│  • Wallet Name                                                  │
│  • Derivation Path (e.g., m/84'/0'/0')                          │
│  • Master Fingerprint                                           │
│  • Has Passphrase flag                                          │
│  • Creation Timestamp                                           │
│  • Accounts, multisig setup, key IDs, Silent Payments pubkeys   │
│                                                                 │
│  Storage: JSON within the sealed vault                          │
│  Encryption: Dual layer (session key + platform)                │
└─────────────────────────────────────────────────────────────────┘
```

#### Secrets (Highly Sensitive) - WalletKeys
```
┌─────────────────────────────────────────────────────────────────┐
│                       Wallet Keys                               │
├─────────────────────────────────────────────────────────────────┤
│  Contents:                                                      │
│  • Key ID (UUID - unique identifier)                            │
│  • Mnemonic Phrase (12 or 24 words)                             │
│  • BIP39 Seed (512-bit, hex-encoded)                            │
│  • Master Fingerprint (8 hex chars)                             │
│  • User Label (e.g., "Key 1", "Cold Storage")                   │
│                                                                 │
│  ARCHITECTURE:                                                  │
│  • Keys are stored SEPARATELY from wallets                      │
│  • Multiple wallets can reference the same key (via keyId)      │
│  • Single-sig wallets have exactly 1 keyId reference            │
│  • Multisig wallets have 0-N keyId references (local signers)   │
│  • Keys only deleted when no wallet references them             │
│                                                                 │
│  IMPORTANT: The raw passphrase is NEVER stored to disk.         │
│  Only the derived BIP39 seed is saved, which is computed        │
│  using PBKDF2 (mnemonic + passphrase). This seed cannot be      │
│  reversed to recover the original passphrase.                   │
│                                                                 │
│  Storage: Session-key encrypted once more, one by one, within   │
│           the sealed vault, so that opening it to list the      │
│           wallets doesn't put seeds in RAM in the clear         │
│  Encryption: Dual layer (session key + platform)                │
└─────────────────────────────────────────────────────────────────┘
```

#### Passphrase-Protected Wallets (Session-Only Passphrase Mode)

Users can choose **not to save their passphrase locally**. In this case:

```
┌─────────────────────────────────────────────────────────────────┐
│               Session-Only Passphrase Mode                      │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  Storage Behavior:                                              │
│  • Mnemonic: Always saved (encrypted)                           │
│  • BIP39 Seed: Base seed (without passphrase) saved to disk     │
│  • Passphrase: NEVER stored to disk in any form                 │
│                                                                 │
│  On Wallet Open:                                                │
│  • User prompted to enter passphrase                            │
│  • Correct BIP39 seed computed in RAM (mnemonic + passphrase)   │
│  • Session seed stored in memory, wiped on logout               │
│                                                                 │
│  Security Benefits:                                             │
│  • Passphrase never touches persistent storage                  │
│  • Even if device seized, passphrase cannot be extracted        │
│  • Protects against malware extracting encrypted storage        │
│  • Higher security for high-value wallets                       │
│  • Passphrase reuse on other services cannot be compromised     │
│                                                                 │
│  Trade-offs:                                                    │
│  • Less convenient (re-entry required each session)             │
│  • User MUST remember passphrase (no recovery possible)         │
│                                                                 │
│  Fingerprint Mismatch Detection:                                │
│  • Master fingerprint displayed in RED if wrong passphrase      │
│  • Stored fingerprint is from the WITH-passphrase derivation    │
│  • Allows user to verify correct passphrase was entered         │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

#### Passphrase Wallets Sharing a Key

A key is stored once per mnemonic + passphrase, even when the wallets using it chose differently about saving the passphrase:

```
┌─────────────────────────────────────────────────────────────────┐
│               Same Seed, Different Choices                      │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  Wallets made from the same mnemonic + passphrase share one     │
│  key, and its stored seed follows the wallets that read it:     │
│  • Creating a wallet that saves the passphrase stores the full  │
│    seed in the key, even if it held only the base seed          │
│  • The full seed stays while a wallet that saves the            │
│    passphrase, or a multisig wallet signing with the key,       │
│    still uses it                                                │
│  • Once every wallet left asks for the passphrase, the key      │
│    goes back to the base seed: when the wallet is deleted, or   │
│    at the next login if that was interrupted                    │
│                                                                 │
│  So while a wallet that saves the passphrase exists, the full   │
│  seed is on disk for every wallet sharing its key, including    │
│  session-only ones. Those still ask for it on every open.       │
│                                                                 │
│  On Wallet Open:                                                │
│  • The stored seed is used only when it matches the wallet's    │
│    fingerprint; otherwise the passphrase is asked for first     │
│  • Auto-open skips a wallet that needs its passphrase           │
│  • A multisig asks for a key's passphrase only when the key     │
│    holds just the base seed                                     │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

#### Adding a Passphrase on Top (Passphrase Shortcut)

The **Passphrase** quick shortcut on an expanded single-sig or Silent Payments wallet card opens the same passphrase dialog for any wallet, including ones created without a passphrase or with one saved locally:

```
┌─────────────────────────────────────────────────────────────────┐
│               Passphrase Shortcut                               │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  • Seed computed in RAM from the STORED MNEMONIC + the entered  │
│    passphrase; the stored seed (and any saved passphrase baked  │
│    into it) is ignored while this session seed exists           │
│  • Nothing written to disk; wallet metadata is unchanged        │
│  • Lasts until the user returns Home, which wipes all loaded    │
│    keys and session seeds                                       │
│  • Fingerprint shown in RED when it differs from the stored one │
│  • Cached Silent Payments pubkeys are only refreshed when the   │
│    loaded fingerprint matches the stored one                    │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

#### Passphrases From Before v4.0.0

MetroVault up to v3.9.5 hashed the BIP-39 passphrase as typed; BIP-39, and the app since v4.0.0, hash it in Unicode NFKD, so a passphrase NFKD changes (an accented letter typed as one character, a ligature, a full-width letter) gives a different wallet under each rule (#111, details in [SEED_GENERATION.md](./SEED_GENERATION.md#passphrases-made-before-v400)). The older reading is kept only to reach keys made with it, and it is narrow by design:

- It is tried only after the BIP-39 seed misses a key the app already holds (the stored fingerprint, or a listed cosigner's xpub), and only for a passphrase NFKD changes. Its seed is used only if it gives that key, with the same xpub proof a cosigner seed always gets. Otherwise the BIP-39 wallet of what was typed opens, exactly as before, so a different passphrase still opens a different (hidden) wallet.
- Nothing records the rule on disk. Which session seeds came from it is held next to them in RAM and wiped with them; the passphrase dialog and the wallet screen warn while it applies.
- Restoring from words and passphrase never picks it on its own: a stateless wallet opens the pre-4.0 wallet only when the user turns on "Use the pre-4.0 reading".
- A saved passphrase opens its wallet from the stored seed, which is unchanged; such a wallet is found only when its passphrase is entered again, through the Passphrase shortcut.

#### Session Seed Memory Security

When session seeds are stored in RAM, they use a specialized `SecureSeedCache` instead of plain String objects:

```
┌─────────────────────────────────────────────────────────────────┐
│               Session Seed Memory Protection                    │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  Problem with Java Strings:                                     │
│  • Strings are IMMUTABLE in the JVM                             │
│  • String contents cannot be overwritten/zeroed                 │
│  • Calling clear() on a map only removes the reference          │
│  • Actual string data remains in heap until garbage collected   │
│  • GC timing is unpredictable - seeds may linger in memory      │
│                                                                 │
│  Solution - SecureSeedCache:                                    │
│  • Seeds stored as byte arrays (SecureByteArray wrapper)        │
│  • Byte arrays CAN be zeroed (filled with 0x00)                 │
│  • On clear(): all bytes zeroed BEFORE removing references      │
│  • On replace: old seed wiped before storing new one            │
│  • Deterministic cleanup - no waiting for GC                    │
│                                                                 │
│  Memory Wipe Flow:                                              │
│                                                                 │
│  sessionSeeds.clear()                                           │
│       │                                                         │
│       ▼                                                         │
│  For each seed:                                                 │
│    1. Get underlying byte array                                 │
│    2. Fill with zeros: Arrays.fill(data, 0)                     │
│    3. Set reference to null                                     │
│       │                                                         │
│       ▼                                                         │
│  Clear map references                                           │
│       │                                                         │
│       ▼                                                         │
│  Seed data is GONE (not waiting for GC)                         │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

#### BIP39 Seed Storage Security

```
┌─────────────────────────────────────────────────────────────────┐
│               BIP39 Seed Storage Model                          │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  Wallet Creation:                                               │
│                                                                 │
│  1. User provides: mnemonic + passphrase                        │
│  2. BIP39 seed derived: PBKDF2(mnemonic, passphrase, 2048 iter) │
│  3. Stored to disk:                                             │
│     • mnemonic (encrypted)                                      │
│     • bip39Seed (512-bit hex, encrypted) ← NOT the passphrase   │
│                                                                 │
│  Why This is Secure:                                            │
│  • PBKDF2 is one-way function (cannot reverse to passphrase)    │
│  • Seed is 512 bits of entropy (infeasible to brute force)      │
│  • Passphrase commonly reused - seed is unique to this wallet   │
│                                                                 │
│  Performance Benefit:                                           │
│  • Wallet loading skips PBKDF2 (seed already derived)           │
│  • Faster app responsiveness on wallet open                     │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

#### Saved Keys in a Multisig Setup

```
┌─────────────────────────────────────────────────────────────────┐
│  Saved Keys in a Multisig Setup                                 │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  A cosigner is this phone's key ("Local") only when a saved     │
│  key's seed derives exactly the xpub the setup lists, at the    │
│  path it lists. The 4-byte fingerprint only picks which saved   │
│  key to try, as for an external cosigner below. BIP-129 asks    │
│  for an exact key match for the same reason: a fingerprint is   │
│  trivial to spoof.                                              │
│                                                                 │
│  Checked:                                                       │
│    • At import, before the setup is shown                       │
│    • At wallet creation, which binds only the keys it proves    │
│    • When a key saved later is bound to an existing multisig    │
│    • In Verify & Register, on the stored setup                  │
│                                                                 │
│  A saved key's fingerprint listed beside another key, or at     │
│  another path, refuses the whole setup, even when another key   │
│  could sign: the wallet's addresses would not need this         │
│  phone's key, though the key would be shown as Local.           │
│                                                                 │
│  A key whose wallets ask for the passphrase stores only its     │
│  base seed, so the import asks for the passphrase. One that     │
│  gives another fingerprint is not kept. The right one is kept   │
│  as a session seed, dropped if the import is refused or         │
│  cancelled, and when Home opens.                                │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

#### Multisig Cosigners Held Off the Device

```
┌─────────────────────────────────────────────────────────────────┐
│  External Multisig Cosigners                                    │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  A multisig cosigner can be marked external: the user keeps its │
│  seed off the phone (a SeedQR card, say) and scans it to sign.  │
│                                                                 │
│  Stored on disk:                                                │
│    • The descriptor, as for any multisig (public data)          │
│    • isExternal = true on that cosigner, nothing more           │
│    • No WalletKeys record, no mnemonic, no seed, no passphrase  │
│                                                                 │
│  Proof, at import and at every signing:                         │
│    • The scanned seed (plus optional passphrase) must derive    │
│      exactly the xpub the setup lists, at the path it lists     │
│    • The 4-byte fingerprint only picks which cosigner to try    │
│    • A misread CompactSeedQR (no checksum) cannot match         │
│                                                                 │
│  Signing order:                                                 │
│    1. Review, registration and change-output checks             │
│    2. Scan the seed (passphrase asked only if needed)           │
│    3. Match, sign, drop: the seed bytes are zeroed once the     │
│       master key exists, and the key object is not kept         │
│                                                                 │
│  A device seized or opened under duress holds no key for it.    │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

### Session Key Lifecycle

```
┌─────────────────────────────────────────────────────────────────┐
│                    Key Lifecycle                                │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  App Start ────► Keys not in memory                             │
│                                                                 │
│  Login ────────► PBKDF2 derives master key (intentionally slow) │
│              └─► HKDF derives wallet key (<1ms)                 │
│              └─► Keys stored in RAM only                        │
│              └─► Locked while PBKDF2 ran: no session starts     │
│                                                                 │
│  Operations ───► Use cached keys (instant)                      │
│                                                                 │
│  Logout ───────► Keys wiped from RAM                            │
│              └─► Arrays overwritten with zeros                  │
│              └─► References set to null                         │
│                                                                 │
│  App Kill ─────► RAM cleared by OS                              │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

All session key state is guarded by a lock: a concurrent emergency wipe
(triggered by lifecycle events) can never hand a partially-zeroed key to an
in-flight encryption — an operation either gets a complete copy of the key or
fails cleanly. The same locking applies to the in-memory seed cache
(`SecureByteArray`).

An unlock spends a second or more deriving its key, and every pause ends the
session (Home, power, an incoming call), so the app can be locked before the
key is ready. That unlock must not then open a session behind the lock.
`SessionKeyManager` counts how many times the session has been cleared. The
unlock reads the count when the user taps Unlock, or when the fingerprint
prompt returns, and the session starts only if the count hasn't changed once
the key is ready. Otherwise the user comes back to the unlock screen with an
empty field. No error is shown, no failed attempt is counted, and fingerprint
unlock stays on. First-run setup works the same way: the password is saved,
no session starts, and the user unlocks with it. A password change moves the
session to the new key only if the session is still on the old password's
key, compared and replaced in one locked step, so a lock in between can't
reopen it. One case isn't covered: an unlock that only begins after the
pause, such as a fingerprint success that the system delivers after it. A
duress unlock is an exception too (see Duress Password below).

Secrets derived during a session are guarded the same way. The seed of an
entered passphrase, a stateless wallet and the keys of a wallet being opened
are all derived on a background thread and kept only at the end, so a lock can
come in between. `SecureSeedCache`, `StatelessWalletManager` and
`WalletRepository` each count how many times they have been cleared, and keep a
result only if the count hasn't changed since the work began. The count is
compared under the same lock that clears them, so a result either arrives
before the clear and is wiped by it, or is dropped. Returning Home clears them
too, and stops work in progress in the same way.

### Password Change

Changing a vault's password re-encrypts that vault's key material atomically:

1. The **old** vault key is re-derived from the old password + that vault's
   stored salt — deliberately *not* taken from the active session, so changing
   the decoy password from a main-vault session (or vice versa) always uses
   the correct key
2. The vault is opened with the old key, its seeds are re-encrypted with the new
   key in memory, and it is sealed under the new key. A seed that was already
   unreadable is kept as it is, and the change is refused if none can be read
3. The new password record (current iteration count, verifier format) and the
   sealed vault are written in a single atomic commit, and with them the end of a
   biometric setup that holds the old password. A crash before the commit
   leaves the vault fully intact under the old password
4. The active session is switched to the new key only if it belongs to the
   vault being changed
5. A new password is rejected if it matches the other vault's password or the
   duress password, with a deliberately neutral error message that reveals
   neither. Checking the old and the new password each derives against all
   three records, so how long the change takes doesn't show what is set up
6. Passwords are changed from a main session only. In a decoy session that
   rejection would answer, with no lockout, whether a guess is the main or the
   duress password. Accepting any new password instead would not help: once
   the decoy password is set to a guess, unlocking with it opens the main
   vault if the guess is the main password

---

## Biometric Authentication

MetroVault supports fingerprint/face unlock as a convenient alternative to password entry, while maintaining strong security guarantees.

### Architecture

```
┌─────────────────────────────────────────────────────────────────┐
│                Biometric Authentication Flow                    │
└─────────────────────────────────────────────────────────────────┘
                              │
                              ▼
┌─────────────────────────────────────────────────────────────────┐
│              Hardware-Backed Key Generation                     │
│                                                                 │
│  • Key stored in Android Keystore (TEE where available)         │
│  • setUserAuthenticationRequired(true)                          │
│  • Key can ONLY be used after valid biometric                   │
└─────────────────────────────────────────────────────────────────┘
                              │
                              ▼
┌─────────────────────────────────────────────────────────────────┐
│           Encrypted Password Storage                            │
│                                                                 │
│  On Setup:                                                      │
│  1. Get or generate the biometric-gated AES key in Keystore     │
│  2. Authenticate with biometric (unlocks key)                   │
│  3. Encrypt the target and password (duress: a random token),   │
│     padded to a size bucket                                     │
│  4. Store the ciphertext + IV as the single slot                │
│                                                                 │
│  On Login:                                                      │
│  1. Initialize cipher with Keystore key                         │
│  2. Authenticate with biometric (unlocks key)                   │
│  3. Decrypt the target and password                             │
│  4. Use password to derive session key (duress: wipe instead)   │
│  5. Refuse if the slot wasn't set up for the vault it opens     │
└─────────────────────────────────────────────────────────────────┘
```

### Security Properties

| Property | Implementation |
|----------|---------------|
| **Algorithm** | AES-256-GCM |
| **Key Storage** | Android Keystore (hardware-backed when available) |
| **Authentication** | BIOMETRIC_STRONG (Class 3 biometrics only) |
| **Key Access** | Requires valid biometric on each use; on API 30+ the key is explicitly pinned to auth-per-use with `AUTH_BIOMETRIC_STRONG` (device credential can never unlock it) |
| **Invalidation** | Key invalidated if biometrics change (new fingerprint enrolled) |

### What the Stored Slot Reveals

Only one biometric target (main, decoy or duress) is active at a time, so
there is a single slot. It is part of the settings, under names that don't depend on
the target, and so is its Keystore alias (`biometric_key`). The target is sealed
inside the ciphertext, together with the password, and the plaintext is padded to a
size bucket (128 bytes for any password up to 124 bytes). So a duress or decoy setup
looks like a main one, and only the fingerprint shows what it opens.

An open vault still has to know whether the slot is its own, to show it in the
Security settings and to keep it in step with a password change. For that the slot
has a tag, an HKDF output of the vault's key and the ciphertext. Without the vault's
password it looks random. The main vault also remembers which slot is the duress one,
so it knows every target. A decoy session learns only whether the slot is its own.

The slot, its tag and the switch that turns biometric unlock on are saved in one write.
A fingerprint opens a vault only if the slot's tag is that vault's. Otherwise the
unlock opens nothing, turns biometric unlock off and asks for the password.

The prompt can open by itself, but never for the duress target, where a finger
resting on the sensor would wipe everything. Setting that up turns the option off.

Releases up to 4.1.0 kept the slot in a file of its own (`biometric_prefs`), and its
target as a code in the settings, written after the slot. The first launch after the
update moves the slot into the settings and then deletes the file and the Keystore
keys no slot needs. Biometric unlock keeps working throughout. If the slot can't be
moved, on a full disk for one, biometric unlock is not offered until a later launch has
moved it, and the target stays in the settings until then. The target goes out of the
settings once it is certain:

- For a main or decoy slot, at the first unlock with that fingerprint. A setup cut
  short between the old release's two writes can have left the two disagreeing, and
  acting on the wrong one could open a vault the user didn't choose, or wipe
- For a duress slot, at the first unlock of the main vault. The app can't tell
  afterwards whether a duress password is set, so the fake session then accepts any
  password in its prompts until the fingerprint is set up again
- For a slot from 4.0.0 or older, only when the fingerprint is set up again. Those
  slots hold the bare password under a Keystore key named after the target
  (`biometric_key_duress`), and can't be re-encrypted without a fingerprint

### Stale Credential Handling

The biometric-stored password can go stale if the vault password is changed:

- A password change removes a slot holding the old password and turns biometric
  unlock off, in the same write. The app then immediately offers to set it up again
  with the new password. **Any outcome other than a successful setup (cancellation,
  error, or the app being killed) leaves biometric unlock off**, so an old password
  never stays armed
- If a biometric unlock ever decrypts a password that no longer matches any
  vault, or not the one it was set up for, biometric unlock is automatically
  disabled with an explanatory message
- Failed logins originating from biometric-decrypted passwords are **not**
  counted toward the rate limiter or the optional data-wipe counter — they are
  machine-originated, not evidence of brute force

### Crypto Object Binding

The biometric prompt uses a **CryptoObject** binding:

```kotlin
// Key can ONLY be used after successful biometric authentication
biometricPrompt.authenticate(promptInfo, BiometricPrompt.CryptoObject(cipher))
```

This ensures:
- The decryption cipher is unusable until biometric succeeds
- Malware cannot extract the password without user's biometric
- The key remains hardware-protected at all times

---

## Brute Force Protection

### Rate Limiting Strategy

MetroVault implements **exponential backoff** to prevent brute force attacks:

```
┌────────────────────────────────────────────────────────────────┐
│                 Failed Attempt Delays                          │
├────────────────────────────────────────────────────────────────┤
│  Attempts 1-2:  No delay (2 free retries for typos)            │
│  Attempt 3:     30 seconds                                     │
│  Attempt 4:     1 minute                                       │
│  Attempt 5:     5 minutes                                      │
│  Attempt 6:     15 minutes                                     │
│  Attempt 7+:    1 hour each                                    │
│  Attempt 20+:   24-hour lockout per failure                    │
└────────────────────────────────────────────────────────────────┘
```

### Attack Mitigation Analysis

```
┌─────────────────────────────────────────────────────────────────┐
│                 Brute Force Comparison                          │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  WITHOUT Rate Limiting (PBKDF2 alone):                          │
│  • Each attempt costs hundreds of ms on-device                  │
│  • 10,000 guesses (every 4-digit PIN): on the order of an hour  │
│                                                                 │
│  WITH Rate Limiting:                                            │
│  • 19 attempts in the first ~13.5 hours, then one per 24 hours  │
│  • 10,000 guesses: ~27 years                                    │
│  • Passwords are at least 8 characters, so real candidate       │
│    lists are far longer                                         │
│                                                                 │
│  Offline, against a stored verifier (reading it needs the       │
│  Keystore key: a rooted device or a Keystore break):            │
│  • No rate limit, but every guess still costs 600,000 PBKDF2    │
│    iterations (210,000 for a legacy record not yet changed)     │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

### Persistence and Clock Manipulation

Rate limit state is **persisted to disk**:
- Survives app restarts and device reboots
- Prevents bypassing via app force-stop: a failed attempt is on disk before the
  app says that the password was wrong
- Stored in separate SharedPreferences file

Because the device is air-gapped, there is no trusted network time and the
wall clock can be freely changed in system settings. To blunt the obvious
bypass (advancing the clock to skip a lockout), every lockout deadline is
recorded against **both** clocks:

- Wall clock (`currentTimeMillis`) — survives reboots
- Monotonic clock (`elapsedRealtime`) — cannot be adjusted by the user

The **stricter of the two** is enforced. Advancing the wall clock therefore
does not shorten a lockout; the only way to reset the monotonic deadline is a
full reboot, after which the wall-clock deadline still applies. This raises
the cost of clock-manipulation attacks without requiring secure time.

### Only the Main Password Resets the Count

The failed-attempt count is cleared by an unlock with the main password and by
a wipe, never by a decoy unlock (typed or by fingerprint). The decoy password
is the one given out under coercion. If a decoy unlock cleared the count, its
holder could guess at the main password twice with no delay, unlock the decoy
to start over, and repeat without ever reaching a lockout or the optional wipe.

The same holder must not get around the count from inside a decoy session
either, so a decoy session shows neither the password settings (see
[Password Change](#password-change)) nor the wipe setting, which it could
otherwise switch off.

Two costs follow, and both are accepted:

- **Typos add up**: wrong passwords typed on days the decoy is used count
  until the next main unlock, so lockouts can start sooner than "in a row"
  suggests, and with the wipe on, four of them erase everything
- **A tell for someone who knows the app**: after a decoy unlock the count
  goes on from where it was, so a person who mistypes on purpose before and
  after it can see that it was not a main unlock. The Security screen of a
  decoy session already shows the same thing (see
  [Plausible Deniability](#technical-implementation))

### Optional Data Wipe on Failed Logins

Users can enable **"Wipe Data on Failed Login"** in the Security settings of
a main session. When enabled, the 4th failed password attempt since the last
main unlock permanently destroys all app data (see
[What a Wipe Destroys](#what-a-wipe-destroys)); a decoy unlock doesn't reset
the count (see [above](#only-the-main-password-resets-the-count)). Failed
attempts originating from biometric unlock never count toward this threshold.
This is an explicit opt-in, protected by a confirmation dialog, intended for
high-threat models where seizure of the device is the primary concern. A decoy
session doesn't show the setting, so it can't switch the wipe off.

### Duress Password and Biometric Duress Wipe

A **duress password** is an optional third password, set from the main vault's
Security settings, that destroys all app data the moment it is entered on the
unlock screen. The same effect can be bound to a fingerprint: the biometric
target selector offers **Duress Wipe** alongside Main and Decoy, and a
successful biometric unlock then wipes instead of opening a vault. Both
complement the decoy password for coercion scenarios where showing a real
wallet is unacceptable.

Behavior:

- **Looks like a normal unlock**: after the wipe the app opens a *duress
  session*, a fake session in decoy mode holding one freshly generated
  12-word Native SegWit wallet ("My Wallet"), so the attacker sees a working
  wallet app rather than an empty or wiped one. Everything in that session,
  including anything the attacker creates, lives only in RAM: `SecureStorage`
  routes both vault files to an in-memory store for as long as the session
  lasts. The first lock or backgrounding ends the session, and with no main
  password left the app then shows first-time setup, like a fresh install.
- **Known limitation: a lock during a duress unlock**: the wipe goes ahead
  whatever happens, so the duress session opens even when the app is locked
  while the duress password (or fingerprint) is being checked, or while the
  wipe runs. The session then opens behind the lock, and the app comes back
  showing the duress wallet. An interrupted main or decoy unlock comes back to
  the unlock screen instead, so someone who interrupts the unlock and knows
  this could tell the two apart. Hiding the difference would need duress
  state that outlives a lock, which every lock is meant to end, and a second
  lock would show it anyway, so this is accepted.
- **In-session prompts**: seed export and other password prompts accept the
  duress password. Its verifier (salt plus one-way HKDF output, never the
  password itself) is the only thing carried across the wipe, copied into the
  RAM store and discarded with the session. After a biometric duress unlock
  with no duress password set, any non-empty password is accepted, since
  there is nothing the user could know. As the record is always there, the tag of
  the duress slot tells whether it is a real one: only the secret behind the
  fingerprint can check it. Like any decoy-mode session, a
  duress session offers no password change.
- **Always available**: the duress password is honored even while the
  rate limiter has locked the screen, and independently of the
  "Wipe Data on Failed Login" toggle. A person under coercion must never be
  told to wait.
- **Unlock screen only**: outside a duress session, every other password prompt
  (seed export, biometric setup, password change) treats the duress password as
  incorrect. A
  biometric-stored main or decoy password is never checked against it; the
  duress fingerprint slot holds a random token, and a successful decrypt of
  that token is the trigger.
- **Never collides**: it must differ from both vault passwords at the time it
  is set, and changing a vault password to the duress value is rejected with
  the same neutral message used for main/decoy collisions. Only a main session
  sets or changes passwords, so a decoy session can't use that rejection to
  learn whether a duress password exists. A collision would otherwise wipe the
  device on a legitimate unlock.
- **Storage**: only a verifier is stored (same PBKDF2 → HKDF record format as
  the vault passwords, next to the main vault). Nothing is encrypted under it,
  so changing it needs no old-password step and it is removable from settings.
  Removing it replaces the record by a random one.
- **Cost and timing**: every unlock attempt, locked out or not, derives the
  typed password against all three records (main, decoy and duress). For a password
  that isn't set, that is a random record or, before an older vault is first opened,
  a derivation against a random salt. A record stored with fewer iterations than new
  ones get is topped up with a throwaway derivation. So every attempt does the same work, and how long the
  answer takes shows neither which passwords are set nor which one matched.
  (Releases up to v4.0.0 ran one derivation per stored record and stopped at
  the first match, so a wrong password took longer with each password set, and
  a decoy unlock took twice as long as a main one.) The three derivations run in
  parallel, so an unlock still takes about as long as one. Precedence is main,
  then decoy, then duress; while locked out, only the duress password is
  acted on. Every later password prompt does the same work too (confirming a
  sensitive action, enabling the fingerprint, changing a password), so its
  timing doesn't show whether the session is a main, decoy or duress one. A
  duress session checks its in-memory record the same way.
- **Safety net**: whenever the app starts, or a session ends, with no main
  password but vault, settings, biometric or lockout data still on disk (a
  duress session's settings writes, or a wipe cut short by a process kill),
  it runs the full wipe before showing setup. At startup this happens off the
  main thread while the splash screen is up; on session end it happens before
  the setup screen is shown. A genuinely fresh install has no such residue and
  is untouched.

### What a Wipe Destroys

Every wipe trigger (failed logins, duress password, duress fingerprint, the
safety net) calls the same routine, which clears and then deletes:

- Main vault data (wallets, keys, password record, duress record)
- Decoy vault data (wallets, keys, password record)
- The biometric ciphertext and its Android Keystore wrapping keys
- User preferences, including biometric and wipe settings
- The Android Keystore key the storage file needs, and the one older releases used
- Rate-limiter state and the in-memory session key
- Every file under the app's `shared_prefs/`, `files/`, `cache/` and
  `no_backup/` directories, including SharedPreferences' `.bak` backups

The storage's Keystore keys are deleted first: without them, whatever remains of
the file, or any copy of it, can't be decrypted. A marker file says that a wipe is
under way and is deleted last. If the app is killed in between, or part of the
wipe fails, a Keystore key that can't be deleted included, the next start reads
nothing, tries the rest again and only then shows setup. Whatever the Keystore
does, the vaults are gone from memory and their file is deleted, so nothing saved
later can bring them back. The first save after a wipe ends it, and makes a new
Keystore key.

The plain preference files are cleared through their live instances and then
deleted directly rather than through `Context.deleteSharedPreferences`, because
that call evicts Android's process-wide cached instance, and an object created
afterwards would hold a second in-memory copy of the same file whose writes
silently clobber the first one's.

---

## Plausible Deniability

MetroVault supports a **decoy password** feature for plausible deniability under duress.

### How It Works

```
┌─────────────────────────────────────────────────────────────────┐
│                   Dual Password System                          │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  MAIN PASSWORD                    DECOY PASSWORD                │
│  ═══════════════                  ═══════════════               │
│  • Real wallets                   • Decoy wallets               │
│  • Real funds                     • Small/fake amounts          │
│  • Full access                    • Appears identical           │
│                                                                 │
│  Same app, same UI - only the password determines which         │
│  wallet set is loaded                                           │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

### Technical Implementation

- **Separate Storage**: Main and decoy data are kept in separate parts of the storage file, and a session reads and writes only its own vault's wallets
- **Independent Keys**: Each password derives its own session key
- **No Cross-References**: Decoy mode has no access to main wallet data, which its key
  can't decrypt
- **Same wallet screens, different Security screen**: wallets look and work
  the same in both modes. The Security screen does not: a decoy session shows
  only what concerns it (fingerprint unlock of the decoy, tap to copy) and none
  of the password, duress or wipe settings, so someone who knows the app can
  tell a decoy session from a main one there. Those settings would let a decoy
  session weaken the main vault's protection: switch the wipe off, or test
  guesses at the main and duress passwords through a password change (see
  [Only the Main Password Resets the Count](#only-the-main-password-resets-the-count))
- **Collision Prevention**: No two of the main, decoy and duress passwords can
  ever be set (or changed) to the same value. Only a main session sets or
  changes passwords, so the rejection never reaches a decoy session
- **Isolated Password Changes**: Changing either vault's password derives keys
  from that vault's own stored record and only re-encrypts that vault — the
  operation is independent of which vault the current session belongs to

### What the Files Reveal

Both vaults, the duress verifier and the settings are in one file, encrypted as a
whole and rewritten as a whole with every save. So the file doesn't show how many
entries it holds, how long they are, or which vault they belong to, and a copy of
it looks the same whether a decoy password, a duress password, both or neither
are set. The same holds inside this layer, for someone who can use the Keystore key
(see [Sealed Vaults](#sealed-vaults), also for the limits).

- **Size**: the contents are padded to 256 KB, enough until one of the two vaults
  outgrows its smallest size of 64 KB, then to 512 KB, and so on. Only the rough
  total of a large collection shows
- **Two copies**: each save encrypts everything anew, so comparing two copies
  shows only that something was saved in between, not what or in which vault. The
  file's modification time likewise only tells when the last save was
- **Limits**: the names of the app's Keystore keys show whether fingerprint unlock is
  or was set up, but not for which password, except for a slot from 4.0.0 or older (see
  [What the Stored Slot Reveals](#what-the-stored-slot-reveals)). The files of
  releases up to 4.1.0 hid less, and copies made of them earlier still do

### Coercion Scenario

If forced to unlock the device:
1. Enter decoy password
2. App shows decoy wallets with minimal funds
3. Attacker sees a functional wallet app
4. Real funds remain hidden and inaccessible

If even the decoy vault must not be shown, enter the
[duress password](#duress-password-and-biometric-duress-wipe) (or use the
duress fingerprint) instead: the app wipes itself and opens a throwaway
wallet in its place.

---

## UI Security Measures

### Screenshot Protection

```kotlin
// Applied in MainActivity, the app's only activity
window.setFlags(
    WindowManager.LayoutParams.FLAG_SECURE,
    WindowManager.LayoutParams.FLAG_SECURE
)
```

This prevents:
- Screenshots
- Screen recording
- Display on non-secure external displays
- App preview in recent apps (shows blank)

### Autofill Prevention

All sensitive input fields use a secure text field (`SecureOutlinedTextField`,
`SecurePasswordTextField`) that:

```kotlin
// Opts the field out of the autofill framework: no fill session is ever
// started, so no suggestions and no "save password?" prompt
Modifier.semantics { contentDataType = ContentDataType.None }

// No autocorrect, no suggestions bar on password fields, and the keyboard's
// incognito flags (no learning, no suggestions)
keyboardOptions.copy(
    autoCorrectEnabled = false,
    keyboardType = if (isPasswordField) KeyboardType.Password else keyboardType,
    platformImeOptions = PlatformImeOptions(
        privateImeOptions = "nm,np,…noLearning,…noSuggestions,…flagNoPersonalizedLearning"
    )
)
```

This prevents:
- Password managers from filling, or offering to save, passwords, passphrases
  and mnemonic phrases
- Keyboard learning from sensitive input, on keyboards that honor the incognito
  flags (Gboard does)
- Autofill popups revealing sensitive fields exist

### Clipboard Security

Every copy goes through `SecurityUtils`. Secrets (private keys, derived
passwords, seed material) are marked sensitive and cleared after 20 seconds;
public values (addresses, xpubs, signatures) stay until the user replaces them.

```kotlin
// Sensitive copies auto-clear after 20 seconds
copyToClipboard(context, label, secretText, sensitive = true)
```

Behavior:
- Data copied to clipboard
- For a sensitive copy, a background timer starts
- After 20 seconds the clipboard is cleared, only if it still holds the same text
- Prevents stale secrets in the clipboard

### Reviewing a Message Before Signing

A signed message can't spend coins, but it is a statement made with the wallet's
key. The scanned request comes from another device, so Sign Message shows
everything the signature covers:

- The address and message of a scanned request (`signmessage`, Coinkite JSON or a
  BIP-322 message PSBT) are read-only and shown in full, above the Sign button.
- What wouldn't show on screen is written out as a mark: `[U+202E]` for a
  right-to-left override, `[2 spaces]` at the end of a line, `[12 line breaks]`
  in place of a run of empty lines. Hidden characters are marked, not refused,
  because honest text has them too (emoji, Persian). The text signed is never
  changed.
- A typed, pasted or plainly scanned message gets the same view when it holds
  hidden parts, or is longer than its field.
- A message over 10,000 characters is not signed, since nobody could review it.
  BIP-322 recommends a few kilobytes at most, and signing a hash of anything
  very large.
- A request for a key that isn't one of the open wallet's own needs an extra
  confirmation, which names the key.

Letters that merely look alike (a Cyrillic "а" for a Latin "a") are not marked.

---

## Air-Gap Security

### Recommended Device Configuration

```
┌─────────────────────────────────────────────────────────────────┐
│              Air-Gapped Device Setup                            │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  ✓ Airplane mode: ENABLED                                       │
│  ✓ WiFi: DISABLED                                               │
│  ✓ Bluetooth: DISABLED                                          │
│  ✓ NFC: DISABLED                                                │
│  ✓ Mobile data: DISABLED / No SIM card                          │
│  ✓ Location services: DISABLED                                  │
│  ✓ USB debugging: DISABLED                                      │
│                                                                 │
│  Recommended: Factory reset before installing MetroVault        │
│  Recommended: Remove Google account / use offline setup         │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

### QR Code Air-Gap Transaction Flow

```
┌───────────────────┐                    ┌───────────────────┐
│   ONLINE DEVICE   │                    │  OFFLINE DEVICE   │
│   (Watch-Only)    │                    │   (MetroVault)    │
└─────────┬─────────┘                    └─────────┬─────────┘
          │                                        │
          │   1. Create unsigned PSBT              │
          │   2. Display as QR code                │
          ├───────────────────────────────────────►│
          │        (Camera scan - no network)      │
          │                                        │
          │                              3. Verify transaction
          │                              4. Sign with private key
          │                              5. Display signed PSBT
          │        (Camera scan - no network)      │
          │◄───────────────────────────────────────┤
          │                                        │
          │   6. Broadcast to network              │
          │                                        │
```

### Mainnet and Testnet Transactions

Nothing in a PSBT says which network it is for. The wallet's own setting
decides the network every address is shown on and every key is taken from, and
a wallet never signs with a key of the other network.

The key paths a coordinator writes into a PSBT carry a hint: the coin type of
BIP-44, `0'` for mainnet and `1'` for the test networks. MetroVault treats it as
a claim. It can refuse, explain, or pick between two wallets that hold the same
key, but it never decides the network a transaction is shown or signed on.
Otherwise a PSBT could turn a test into a payment with real bitcoin.

When an open wallet meets a PSBT for the other network, it first proves the
claim: the wallet's seed gives the declared key at the declared path, and the
coin is locked to that key. A coin with no declared key is looked up among the
wallet's addresses on the other network instead. A multisig wallet compares its
setup's cosigner keys. Then a message takes the place of the review, which would
otherwise write the addresses for the wrong network and call the wallet's own
change someone else's.

- **A saved single-key wallet** can be switched there, after a confirmation. It
  stays on the new network until it is switched back. Nothing switches by itself,
  and the PSBT is read again from the start afterwards.
- **A multisig wallet** can't be switched, since its cosigner keys are for one
  network.
- **A stateless wallet** has no saved setting, so its seed is opened again.

Signing checks the network again, whatever the review showed. When a PSBT mixes a
single-key wallet's own inputs with inputs for the other network, the wallet signs
its own and names the others. The test networks share one coin type, so MetroVault
says "testnet" and can't tell which one a PSBT was made for.

---

## PSBT Files

PSBTs can also travel as files, on a microSD card, a USB drive or the phone's
own storage. This is off by default: **Settings → Advanced → PSBT files**.
Turning it on says what it costs: the app locks each time a file is opened or
saved, and anyone who gets a file can see its addresses and amounts. While it
is off, neither button exists, and a signed PSBT too large for QR codes says
where to turn it on.

The setting is shared by the main and decoy passwords, like the settings
around it. The "Open file" button on the unlock screen, shown before any
password, therefore looks the same whichever password comes next. A duress
unlock resets it along with every other setting.

### No New Permission

Files go through Android's own file picker (the Storage Access Framework):
`ACTION_OPEN_DOCUMENT` to open one, `ACTION_CREATE_DOCUMENT` to save one. The
picker is Android's own app, and picking a file is what gives MetroVault access
to that file and to nothing else. The manifest is unchanged: it still asks for
`CAMERA` and `USE_BIOMETRIC` only, with no storage permission, and declares no
file types or links that other apps could open MetroVault with. `ManifestTest`
pins both.

- **Android's providers only.** The picker is asked to hide providers that
  fetch from a network (`EXTRA_LOCAL_ONLY`). Before opening anything,
  MetroVault also refuses a document that isn't a `content://` address from
  Android's own storage, Downloads or media providers. Without that check, a
  `file://` address would be opened with MetroVault's own rights, which reach
  its private files, the encrypted wallet files included. Other apps'
  providers, such as file managers and cloud drives, are refused too.
- **How long access lasts.** Android lets an app use a picked document until
  the activity that received it closes, and never past a restart. MetroVault
  has a single activity, so access lasts as long as the app stays open, locks
  included. MetroVault never asks to keep it (no
  `takePersistableUriPermission`) and never stores the document's address: a
  file is touched only by the one open or save it was picked for.

### Opening a File

"Open file" sits on the unlock screen, so the PSBT is picked first and one
unlock is enough.

- **Read once, within bounds.** At most 4 MB is read, in one pass, and
  everything after works on that copy: changing the file later can't change
  what is reviewed or signed. A storage device that stops answering is given
  up on after 10 seconds.
- **PSBTs only.** The content decides, never the name: a binary PSBT (BIP-174,
  v0 or v2), or its base64 or hex text. A BIP-322 message-signing PSBT opens in
  Sign Message, which shows the message before signing it. Anything else is
  refused as "not a PSBT" without being looked into: a file is no way in for a
  seed, a private key, a descriptor or plain text. The one exception is a
  finished transaction, recognized only to tell the user they picked the wrong
  file of a pair.
- **Waiting for the unlock.** The PSBT waits in memory for at most five
  minutes, and is handed out once. Leaving the app before unlocking drops it;
  a rotation doesn't. It holds no secret, and it comes up the same way after a
  main, decoy or duress unlock, so its absence can't tell an onlooker which
  password was used. Nothing from before the lock is remembered: the PSBT names
  its wallet by key fingerprint and is routed like a QR scanned on Home, and
  every review and signing check applies as it does to a scanned PSBT.
- **Its name.** The review says which file the PSBT came from, and only the
  review: the name is never shown before the unlock. Any app or device can name
  a file anything, so the name is cleaned first. Control and formatting
  characters are removed: `tx`, then a right-to-left override (U+202E), then
  `gpj.psbt` would read as `txtbsp.jpg`. Stacked marks are capped too, and a
  long name loses its middle so that its extension still shows.

### While the Picker Is Open

Opening the picker pauses MetroVault, and every pause ends the session, as Home
or the power button do. Keys, passphrases, a stateless wallet and loaded
wallets are wiped, and the session gate takes every screen but Unlock out of
the composition. What stays in memory meanwhile:

| Picker opened to | Kept in memory |
|------------------|----------------|
| Open a file | Nothing beyond what any lock keeps |
| Save a file | The signed PSBT or finalized transaction, and the file name to suggest. Neither is a secret |

A stateless wallet is erased by that lock, so it can't take a PSBT from a file:
open those by QR. It can still save what it signed.

### Saving a File

"Save to File" sits under the signed QR, on Sign PSBT and after signing a
message PSBT in Sign Message, and saves what is on screen:

| On screen | Saved as | Suggested name |
|-----------|----------|----------------|
| Signed PSBT | Binary BIP-174 | `a1b2c3d4-signed.psbt` |
| Finalized transaction | Hex text | `a1b2c3d4-final.txn` |

Both are parsed before they are saved, so nothing else can end up in a file.
The name is the first 8 characters of the transaction ID, never the wallet's
name. For a PSBT that spends legacy or nested SegWit coins, that ID changes
once the transaction is finalized.

The file is written, flushed to the storage device and read back before
MetroVault calls it saved. A file left empty, incomplete or different is
deleted, so a broken file never passes for a good one. A file being replaced is
kept when the write failed before changing it. Saving needs no session, so it finishes behind the lock, and the unlock screen
then says how it ended. That message is held in memory only, and forgotten when
the app is left or unlocked. After the unlock the app opens Home with nothing
kept: showing the signed QR again means signing again.

When a signed PSBT would take more than 150 QR codes, the screen recommends
saving it as a file.

### What Files Leave Behind

A file is plain data on storage MetroVault doesn't control. Nothing saved is
encrypted, and what Android keeps about a file is out of the app's reach:

- Anyone who gets the file sees the transaction: its addresses and amounts,
  and in a PSBT the wallet's key fingerprints and derivation paths. A
  transaction is public once broadcast; until then it is private.
- Android may index saved files and list them under Recent in its Files app,
  and its picker may remember the last folder MetroVault used. A name like
  `a1b2c3d4-signed.psbt` tells anyone who can unlock the phone that it signs
  Bitcoin transactions.
- Delete files from the card and from the phone once they have done their job.
  [DEVICE_SETUP.md](DEVICE_SETUP.md#moving-psbts-by-file-optional) says how.

### Cards and USB Drives

A card or drive moves between this phone and online devices, so it carries
data both ways. Into the phone comes only a PSBT, read within bounds by
vaultovich and reviewed on screen before anything is signed. Out of the phone
goes only what the user saves. A USB device, though, can be more than a drive:
Android accepts USB keyboards, and a device built to pose as one can type into
the phone. A microSD card can't. Prefer one, use a USB drive only if you trust
it, and plug it in only while moving a file. Android also scans whatever is
inserted for photos, music and videos, outside MetroVault, so keep nothing else
on it.

### Known Limits

- Asking for the camera pauses the app too. If a multisig with a cosigner held
  on a SeedQR card asks for the camera for the first time while signing a PSBT
  from a file, the permission dialog locks the app and the PSBT is dropped.
  Open the file again. This happens only while MetroVault doesn't have the
  camera yet.

---

## Cryptographic Standards

### Algorithms Used

| Purpose | Algorithm | Standard |
|---------|-----------|----------|
| Password Hashing | PBKDF2-HMAC-SHA256 | NIST SP 800-132 |
| Key Derivation | HKDF-SHA256 | RFC 5869 |
| Data Encryption | AES-256-GCM | NIST SP 800-38D |
| Biometric Key | AES-256-GCM (Keystore) | Android Keystore API |
| Key Encryption (ESP) | AES-256-SIV | RFC 5297 |
| Random Generation | SecureRandom | Android platform CSPRNG |

### Bitcoin Cryptography (secp256k1)

All elliptic-curve operations (signing, verification, ECDH) use
[bitcoin-core/secp256k1](https://github.com/bitcoin-core/secp256k1) — the reference
implementation used by Bitcoin Core — via ACINQ's
[secp256k1-kmp](https://github.com/ACINQ/secp256k1-kmp) JNI bindings. Release APKs build the
native library **from source** (see [FDROID_BUILD.md](FDROID_BUILD.md)) with compact
precomputed multiplication tables (`ECMULT_WINDOW_SIZE=4`, `ECMULT_GEN_KB=2`) — a supported,
upstream-CI-tested build configuration that trades a small constant-factor slowdown for ~4 MB
of APK size. Table size affects only speed: signatures are byte-identical (deterministic
nonces per RFC 6979 / BIP-340) and signing remains constant-time in every configuration.

As a second line of defense against side channels (timing, power, radio emissions), release
builds also randomize the libsecp256k1 context with 32 bytes from the system's random generator
when it is created, once per app process. This blinds the multiplications by secret scalars that
signing and public key creation perform. secp256k1-kmp never does this itself, so the release
build patches it in (`.github/secp256k1-randomize.patch`). It changes no key, nonce or signature.
Two limits: libsecp256k1 does not blind ECDH, which relies on constant-time code alone, and debug
builds use the prebuilt library from Maven Central, whose context is not randomized.

### OWASP Compliance

| Requirement | MetroVault Implementation | Status |
|-------------|--------------------------|--------|
| PBKDF2-HMAC-SHA256 iterations ≥ 600,000 | 600,000 for new records (legacy records upgraded at next password change) | ✓ |
| Salt ≥ 128 bits | 256-bit salt | ✓ |
| Don't store password-equivalent material | One-way HKDF verifier stored; master key never persisted | ✓ |
| Use authenticated encryption | AES-GCM with 128-bit tag | ✓ |
| Rate limit login attempts | Exponential backoff + 24h lockout, dual-clock enforcement | ✓ |
| Secure key storage | Android Keystore (hardware-backed where available) | ✓ |

---

## Security Reporting

If you discover a security vulnerability in MetroVault, please report it responsibly:

1. **Do not** open a public GitHub issue
2. Email the maintainer directly (check repository for contact)
3. Provide detailed reproduction steps
4. Allow reasonable time for a fix before disclosure

---

## Summary

MetroVault implements multiple layers of security to protect your Bitcoin:

| Layer | Protection |
|-------|------------|
| **Air-Gap** | No network = no remote attack surface |
| **Password** | PBKDF2 (600k iterations for new records) slows offline brute force |
| **Verifier Storage** | Only a one-way verifier is stored — it cannot yield the encryption key |
| **Encryption** | Dual-layer AES-256-GCM protects each vault as a whole at rest: seeds, wallet names, fingerprints and multisig setups |
| **Biometrics** | Hardware-backed keys with crypto binding; stale credentials auto-disabled |
| **Rate Limiting** | Exponential backoff on both wall and monotonic clocks |
| **Optional Wipe** | Opt-in destruction of all data after 4 consecutive failed logins |
| **Duress Unlock** | Optional password or fingerprint that wipes all data at unlock and opens a throwaway wallet in its place |
| **Plausible Deniability** | Decoy password protects against coercion; a single padded storage file that holds the same parts in every setup, and same-cost password checks, don't show whether a decoy or duress password is set |
| **UI Hardening** | Screenshot/autofill/clipboard protection |
| **PSBT Files** | Off by default; Android's own picker with no new permission; PSBTs only, read once within bounds |

The combination of these measures means that even if an attacker has physical access to your device, they cannot access your Bitcoin without your password (and defeating rate limiting, PBKDF2 costs, and hardware-backed encryption).
