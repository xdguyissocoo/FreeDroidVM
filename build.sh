#!/data/user/0/ai.antigem/files/usr/bin/bash
# Build FreeDroidVM.apk
# - Pure-Java universal decompression (xz/gz/bz2/zst/zip/lzma/zlib/tar) works on EVERY ABI
# - Native PTY JNI is compiled for every Android cross-compiler available on this machine
# - Bundled PRoot helpers and QEMU ARM64 runtime are included when present
set -euo pipefail
cd "$(dirname "$0")"

ANDROID_JAR="${ANDROID_JAR:-/data/user/0/ai.antigem/files/usr/tmp/android-33.jar}"
if [ ! -f "$ANDROID_JAR" ]; then
  ANDROID_JAR="/data/user/0/ai.antigem/files/home/projects/ArchLauncher/libs/android-33-ext5/android.jar"
fi
AAPT2="${AAPT2:-aapt2}"
D8="${D8:-d8}"
APKSIGNER="${APKSIGNER:-apksigner}"
JAVAC="${JAVAC:-javac}"
KEYTOOL="${KEYTOOL:-keytool}"
OUT="${OUT:-./FreeDroidVM.apk}"
KEYSTORE="${KEYSTORE:-keystore/debug.keystore}"
BUILD=build

# ABI -> default cross compiler (override with CC_<ABI> if your NDK uses different names)
ABI_COMPILERS=(
  "arm64-v8a:aarch64-linux-android-clang"
  "x86_64:x86_64-linux-android-clang"
  "armeabi-v7a:armv7a-linux-androideabi-clang"
  "x86:i686-linux-android-clang"
)

for tool in "$AAPT2" "$D8" "$APKSIGNER" "$JAVAC" "$KEYTOOL"; do
  command -v "$tool" >/dev/null 2>&1 || { echo "ERROR: '$tool' not found" >&2; exit 1; }
done
[ -f "$ANDROID_JAR" ] || { echo "ERROR: android.jar not found" >&2; exit 1; }

rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/apk" "$BUILD/native/lib"

echo "==> Prepare bundled QEMU runtime"
if [ ! -f app/src/main/assets/qemu/bin/qemu-system-aarch64 ]; then
  tar -xzf runtime/qemu-runtime.tar.gz -C app/src/main/assets
fi

echo "==> Build native PTY library for available ABIs"
BUILT_ABIS=0
for entry in "${ABI_COMPILERS[@]}"; do
  abi="${entry%%:*}"
  default_cc="${entry#*:}"
  var="CC_${abi//-/}"
  cc="${!var:-$default_cc}"
  if [ -n "${CC:-}" ] && [ "$abi" = "arm64-v8a" ]; then cc="$CC"; fi
  if ! command -v "$cc" >/dev/null 2>&1; then
    echo "    skip $abi (no '$cc')"
    continue
  fi
  mkdir -p "$BUILD/native/lib/$abi"
  "$cc" -shared -fPIC -O2 -Wall \
    -o "$BUILD/native/lib/$abi/libfdvmpty.so" \
    app/src/main/jni/term.c \
    -llog
  if [ -d "app/src/main/jniLibs/$abi" ]; then
    cp app/src/main/jniLibs/$abi/libdd*.so "$BUILD/native/lib/$abi/" 2>/dev/null || true
  fi
  echo "    built $abi ($cc)"
  BUILT_ABIS=$((BUILT_ABIS + 1))
done
if [ "$BUILT_ABIS" -eq 0 ]; then
  echo "ERROR: no Android C cross-compiler found. Set CC or CC_arm64_v8a." >&2
  exit 1
fi

echo "==> Compile resources"
"$AAPT2" compile --dir app/src/main/res -o "$BUILD/res.zip"

echo "==> Link resources"
"$AAPT2" link -I "$ANDROID_JAR" \
  --manifest app/src/main/AndroidManifest.xml \
  --java "$BUILD/gen" \
  -A app/src/main/assets \
  --min-sdk-version 26 \
  --target-sdk-version 33 \
  -o "$BUILD/apk/base.apk" \
  "$BUILD/res.zip"

echo "==> Compile Java"
LIBJARS=(libs/*.jar)
LIBCP=""
for j in "${LIBJARS[@]}"; do LIBCP="$LIBCP:$j"; done
find "$BUILD/gen" app/src/main/java -name '*.java' > "$BUILD/sources.txt"
"$JAVAC" -source 1.8 -target 1.8 -nowarn \
  -classpath "$ANDROID_JAR$LIBCP" \
  -d "$BUILD/classes" \
  @"$BUILD/sources.txt"

echo "==> Dex (app + pure-Java compression libraries)"
find "$BUILD/classes" -name '*.class' > "$BUILD/classes.txt"
"$D8" --lib "$ANDROID_JAR" --min-api 26 --output "$BUILD/apk" @"$BUILD/classes.txt" "${LIBJARS[@]}"

echo "==> Package APK"
cp "$BUILD/apk/base.apk" "$BUILD/apk/unsigned.apk"
( cd "$BUILD/apk" && zip -q -u unsigned.apk classes.dex )
( cd "$BUILD/native" && zip -q -r "../apk/unsigned.apk" lib )

echo "==> Sign"
mkdir -p "$(dirname "$KEYSTORE")"
if [ ! -f "$KEYSTORE" ]; then
  "$KEYTOOL" -genkeypair \
    -keystore "$KEYSTORE" -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=FreeDroidVM, OU=Dev, O=Antigem, L=NA, S=NA, C=US" 2>/dev/null
fi

"$APKSIGNER" sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
  --out "$OUT" "$BUILD/apk/unsigned.apk"
rm -f "$OUT.idsig"

echo "==> Done: $(cd "$(dirname "$OUT")" && pwd)/$(basename "$OUT")"
ls -lh "$OUT"
