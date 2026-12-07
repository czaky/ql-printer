#!/usr/bin/env bash
# Builds the QL-Printer APK.
# Requires: JDK 11+, Android build-tools (aapt2, d8, zipalign, apksigner), and android.jar.
# Usage:    BT=/path/to/build-tools AJ=/path/to/android.jar ./build.sh
set -e

BT="${BT:?Set environment variable BT to Android build-tools directory (aapt2, d8, ...)}"
AJ="${AJ:?Set environment variable AJ to android.jar}"

# Version (override via environment variables if needed):
VERSION_CODE="${VERSION_CODE:-47}"
VERSION_NAME="${VERSION_NAME:-3.3.3}"
ARCHIVE_DIR="releases"

cd "$(dirname "$0")"
rm -rf build
mkdir -p build/gen build/classes

echo "[1/6] Compiling resources ..."
"$BT/aapt2" compile --dir res -o build/res.zip

echo "[2/6] Linking resources (APK skeleton + R.java) ..."
"$BT/aapt2" link -o build/base.apk -I "$AJ" \
    --manifest AndroidManifest.xml \
    --java build/gen \
    --min-sdk-version 21 --target-sdk-version 34 \
    --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
    build/res.zip

echo "[3/6] Compiling Java ..."
find src -name '*.java' > build/sources.txt
find build/gen -name '*.java' >> build/sources.txt
javac -encoding UTF-8 -source 8 -target 8 -Xlint:none \
    -bootclasspath "$AJ" -classpath "$AJ" \
    -d build/classes @build/sources.txt

echo "[4/6] Generating DEX ..."
mkdir -p build/dex
"$BT/d8" --release --lib "$AJ" --min-api 21 --output build/dex \
    $(find build/classes -name '*.class')

echo "[5/6] Packaging & aligning APK ..."
if command -v zip >/dev/null 2>&1; then
    (cd build/dex && zip -q ../base.apk classes.dex)
else
    python3 -c 'import zipfile; z=zipfile.ZipFile("build/base.apk","a",zipfile.ZIP_DEFLATED); z.write("build/dex/classes.dex","classes.dex"); z.close()'
fi
"$BT/zipalign" -f 4 build/base.apk build/aligned.apk

echo "[6/6] Signing APK ..."
# keytool may live only in the JDK bin directory (not on PATH)
command -v keytool >/dev/null 2>&1 || \
    export PATH="$(dirname "$(readlink -f "$(command -v javac)")"):$PATH"
if [ ! -f keystore.jks ]; then
    keytool -genkeypair -keystore keystore.jks -alias ql \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass qlprint -keypass qlprint \
        -dname "CN=QL-Printer" >/dev/null 2>&1
    KS_PASS=qlprint
    echo "  Created new signing key: keystore.jks (password: qlprint)"
fi
if [ -z "${KS_PASS:-}" ]; then
    read -rsp 'Keystore password: ' KS_PASS; echo >&2
fi
"$BT/apksigner" sign --ks keystore.jks --ks-pass pass:"$KS_PASS" --key-pass pass:"$KS_PASS" \
    --out "QL-Printer.apk" build/aligned.apk
"$BT/apksigner" verify --print-certs "QL-Printer.apk" | head -3

mkdir -p "$ARCHIVE_DIR"
cp -f "QL-Printer.apk" \
    "$ARCHIVE_DIR/QL-Printer_v${VERSION_NAME}_code${VERSION_CODE}.apk"

echo
echo "Built  : $(pwd)/QL-Printer.apk"
echo "Archive: $(pwd)/$ARCHIVE_DIR/QL-Printer_v${VERSION_NAME}_code${VERSION_CODE}.apk"
