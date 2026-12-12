#!/usr/bin/env bash
# Build manual RemoteDroid (id.remotedroid.app) tanpa Gradle.
# Pipeline: aapt2 compile/link -> kotlinc -> javac (R.java) -> d8 -> zipalign -> apksigner
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_DIR="$ROOT_DIR/app"
SRC_DIR="$APP_DIR/src/main"
BUILD_DIR="$APP_DIR/build"
OUT_APK="$ROOT_DIR/remotedroid-debug.apk"

SDK="$HOME/workspace/android-sdk"
BT="$SDK/build-tools/35.0.0"
ANDROID_JAR="$SDK/platforms/android-35/android.jar"
KOTLIN_HOME="$HOME/workspace/tools/kotlin-1.9.24/kotlinc"
KOTLIN_STDLIB="$KOTLIN_HOME/lib/kotlin-stdlib.jar"
KEYSTORE="$APP_DIR/debug.keystore"

export JAVA_HOME="$HOME/workspace/jdk21"
export PATH="$JAVA_HOME/bin:$BT:$PATH"

VERSION_CODE=1
VERSION_NAME="1.0.0"

echo "== 0. Cek toolchain =="
for required in "$JAVA_HOME/bin/java" "$JAVA_HOME/bin/javac" "$JAVA_HOME/bin/keytool" \
  "$ANDROID_JAR" "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner" \
  "$KOTLIN_HOME/bin/kotlinc" "$KOTLIN_STDLIB"; do
  if [ ! -e "$required" ]; then
    echo "ERROR: tidak ditemukan: $required" >&2
    exit 1
  fi
done

echo "== 1. Bersihkan direktori build =="
rm -rf "$BUILD_DIR" "$OUT_APK" "${OUT_APK}.idsig"
mkdir -p "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex"

echo "== 2. aapt2 compile resources =="
"$BT/aapt2" compile --dir "$SRC_DIR/res" -o "$BUILD_DIR/app-res.zip"

echo "== 3. aapt2 link resources & manifest =="
"$BT/aapt2" link \
  -o "$BUILD_DIR/app-unsigned.apk" \
  --manifest "$SRC_DIR/AndroidManifest.xml" \
  -I "$ANDROID_JAR" \
  "$BUILD_DIR/app-res.zip" \
  --java "$BUILD_DIR/gen" \
  --min-sdk-version 26 \
  --target-sdk-version 35 \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME"

echo "== 4. kotlinc compile sumber Kotlin =="
mapfile -t KT_SOURCES < <(find "$SRC_DIR/java" -name '*.kt' | sort)
mapfile -t R_JAVA < <(find "$BUILD_DIR/gen" -name 'R.java' | sort)
echo "File Kotlin: ${#KT_SOURCES[@]}"
echo "File R.java: ${#R_JAVA[@]}"

"$KOTLIN_HOME/bin/kotlinc" -J-Xmx768m \
  "${KT_SOURCES[@]}" "${R_JAVA[@]}" \
  -cp "$ANDROID_JAR" \
  -d "$BUILD_DIR/classes" \
  -jvm-target 1.8

echo "== 5. javac compile R.java =="
if [ "${#R_JAVA[@]}" -gt 0 ]; then
  "$JAVA_HOME/bin/javac" -J-Xmx512m -Xlint:-options --release 8 \
    -cp "$ANDROID_JAR" \
    -d "$BUILD_DIR/classes" \
    "${R_JAVA[@]}"
fi

echo "== 6. d8 =="
(cd "$BUILD_DIR/classes" && "$JAVA_HOME/bin/jar" cf "$BUILD_DIR/app-classes.jar" .)
"$BT/d8" \
  --min-api 26 \
  --lib "$ANDROID_JAR" \
  --output "$BUILD_DIR/dex" \
  "$BUILD_DIR/app-classes.jar" \
  "$KOTLIN_STDLIB"
ls -lh "$BUILD_DIR/dex/"

echo "== 7. Masukkan classes*.dex ke APK =="
python3 - "$BUILD_DIR/app-unsigned.apk" "$BUILD_DIR/dex" <<'PY'
import glob, os, sys, zipfile
apk_path, dex_dir = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk_path, "a", zipfile.ZIP_DEFLATED) as zf:
    for dex in sorted(glob.glob(os.path.join(dex_dir, "classes*.dex"))):
        name = os.path.basename(dex)
        zf.write(dex, name)
        print(f"Ditambahkan {name} ({os.path.getsize(dex)} byte)")
PY

echo "== 8. zipalign =="
"$BT/zipalign" -f -p 4 "$BUILD_DIR/app-unsigned.apk" "$BUILD_DIR/app-aligned.apk"

echo "== 9. Keystore debug & tanda tangan =="
if [ ! -f "$KEYSTORE" ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair \
    -keystore "$KEYSTORE" \
    -alias androiddebugkey \
    -storepass android \
    -keypass android \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -dname "CN=Android Debug,O=RemoteDroid,C=ID" \
    -noprompt
fi

"$BT/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-pass pass:android \
  --key-pass pass:android \
  --ks-key-alias androiddebugkey \
  --out "$OUT_APK" \
  "$BUILD_DIR/app-aligned.apk"

echo "== Selesai =="
ls -lh "$OUT_APK"
sha256sum "$OUT_APK"
