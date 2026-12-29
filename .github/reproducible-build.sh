#!/bin/bash
# Reproducible release build for F-Droid parity. Runs inside
# registry.gitlab.com/fdroid/fdroidserver:buildserver-trixie. Builds secp256k1
# from source (matching the fdroiddata recipe) so the released APK is
# byte-identical to F-Droid's reproducible build.
set -euxo pipefail
export ANDROID_HOME=/opt/android-sdk

# Prints the one value a sed script extracts from a file, or fails the build.
extract_one() {
  local value
  value=$(sed -n "$1" "$2")
  if [ -z "$value" ] || [ "$(printf '%s\n' "$value" | wc -l)" -ne 1 ]; then
    echo "Could not read exactly one value from $2" >&2
    exit 1
  fi
  printf '%s' "$value"
}

# Host build tools the image lacks (build-android.sh calls bare cmake/make).
apt-get update && apt-get install -y make g++ cmake
git config --global --add safe.directory '*'

# Build secp256k1-kmp from source -> mavenLocal. The version is the one the app
# resolves (the version catalog), so a bump there is the only edit needed: a
# mismatch would leave Gradle to take the prebuilt .so from Maven Central.
SECP_VERSION=$(extract_one 's/^secp256k1 = "\([^"]*\)"\r\{0,1\}$/\1/p' gradle/libs.versions.toml)
git clone --recursive --branch "v$SECP_VERSION" --depth 1 \
  https://github.com/ACINQ/secp256k1-kmp.git /tmp/secp256k1-kmp

# The NDK and CMake that tag pins, which are also what .github/fdroid_mr.py
# writes into the fdroiddata recipe. Disable pipefail for the sdkmanager line so
# `yes` getting SIGPIPE (exit 141) when sdkmanager closes its stdin does not
# fail the build; sdkmanager's own exit status still gates success.
# Its version catalog holds them since 0.26.0; the greps make sure the JNI build
# still takes them from there.
grep -q 'ndkVersion = libs.versions.android.ndk.get()' /tmp/secp256k1-kmp/jni/android/build.gradle.kts
grep -q 'version = libs.versions.android.cmake.get()' /tmp/secp256k1-kmp/jni/android/build.gradle.kts
NDK_VERSION=$(extract_one 's/^android-ndk = "\([^"]*\)"$/\1/p' \
  /tmp/secp256k1-kmp/gradle/libs.versions.toml)
CMAKE_VERSION=$(extract_one 's/^android-cmake = "\([^"]*\)"$/\1/p' \
  /tmp/secp256k1-kmp/gradle/libs.versions.toml)
set +o pipefail
yes | sdkmanager "ndk;$NDK_VERSION" "cmake;$CMAKE_VERSION" >/dev/null
set -o pipefail
export PATH="$ANDROID_HOME/cmake/$CMAKE_VERSION/bin:$PATH"
# Reproducibility: drop the GNU build-id from the JNI .so. The linker derives it
# from the (path-bearing) debug info, so without this the stripped lib differs by
# build path. With it, the stripped .so is byte-identical regardless of path,
# matching F-Droid. The fdroiddata recipe MUST apply this same line.
grep -q 'add_library( *secp256k1-jni ' /tmp/secp256k1-kmp/jni/android/src/main/CMakeLists.txt
echo 'target_link_options( secp256k1-jni PRIVATE -Wl,--build-id=none )' \
  >> /tmp/secp256k1-kmp/jni/android/src/main/CMakeLists.txt
# APK size: build libsecp256k1 with small precomputed ecmult tables (~1.1 MB ->
# ~2.5 KB of .rodata per ABI). Supported upstream configurations (window sizes
# 2..15 and gen tables 2/22/86 KiB ship pre-generated in the source); identical
# signatures and constant-time signing, only a speed/size trade — the window-15
# default is tuned for sustained block validation, not a one-shot signer.
# The fdroiddata recipe MUST apply this same sed.
sed -i 's/-DBUILD_SHARED_LIBS=OFF/-DBUILD_SHARED_LIBS=OFF -DSECP256K1_ECMULT_WINDOW_SIZE=4 -DSECP256K1_ECMULT_GEN_KB=2/' \
  /tmp/secp256k1-kmp/native/build.gradle.kts
# Fail loudly if upstream ever changes the string the sed keys on: a silent
# no-op would quietly ship the full-size tables again.
grep -q 'SECP256K1_ECMULT_GEN_KB=2' /tmp/secp256k1-kmp/native/build.gradle.kts
# Side-channel hardening (#38): randomize the signing context when it is created,
# which upstream never does. git apply fails the build if the patch stops fitting.
# The fdroiddata recipe MUST apply this same file.
git -C /tmp/secp256k1-kmp apply < .github/secp256k1-randomize.patch
( cd /tmp/secp256k1-kmp && gradle :jni:android:publishToMavenLocal )

# Resolve the from-source artifact ahead of Maven Central.
sed -i 's/mavenCentral()/mavenLocal(); mavenCentral()/' settings.gradle.kts

# Sign with the release keystore (kept in /tmp, out of the mounted workspace).
echo "$KEYSTORE_BASE64" | base64 -d > /tmp/release.keystore
chmod +x ./gradlew  # gradlew is stored mode 644 in git; checkout lacks the exec bit
KEYSTORE_PATH=/tmp/release.keystore ./gradlew assembleRelease

# Log the native lib sizes as a sanity check: compact-table builds are a few
# hundred KB per ABI, the stock Maven Central .so is 1.3-1.5 MB. Informational.
unzip -l app/build/outputs/apk/release/*.apk | grep 'libsecp256k1-jni.so' || true
