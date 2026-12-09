#!/usr/bin/env bash
# Builds the QL-Printer APK.
# Requires: JDK 11+, Android build-tools (aapt2, d8, zipalign, apksigner), and android.jar.
# Usage:    BT=/path/to/build-tools AJ=/path/to/android.jar ./build.sh
#           (UNSIGNED=1 stops after zipalign and leaves build/aligned.apk for external signing)
set -e

BT="${BT:?Set environment variable BT to Android build-tools directory (aapt2, d8, ...)}"
AJ="${AJ:?Set environment variable AJ to android.jar}"

# Version (override via environment variables if needed):
VERSION_CODE="${VERSION_CODE:-68}"
VERSION_NAME="${VERSION_NAME:-3.7.11}"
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
    --min-sdk-version 21 --target-sdk-version 35 \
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

echo "[5/6] Packaging & aligning APK (deterministic timestamps) ..."
python3 - <<'PY'
import os, zipfile
FIXED_DT = (1981, 1, 1, 1, 1, 2)
src_apk = "build/base.apk"
tmp_apk = "build/base_det.apk"
entries = []
with zipfile.ZipFile(src_apk, "r") as zin:
    for info in zin.infolist():
        entries.append((info.filename, info.compress_type, zin.read(info.filename)))
with open("build/dex/classes.dex", "rb") as f:
    entries.append(("classes.dex", zipfile.ZIP_DEFLATED, f.read()))
entries.sort(key=lambda x: x[0])
with zipfile.ZipFile(tmp_apk, "w") as zout:
    for name, ctype, data in entries:
        zi = zipfile.ZipInfo(name, date_time=FIXED_DT)
        zi.compress_type = ctype
        zi.external_attr = 0o644 << 16
        zout.writestr(zi, data)
os.replace(tmp_apk, src_apk)
PY
"$BT/zipalign" -f 4 build/base.apk build/aligned.apk

if [ "${UNSIGNED:-0}" = "1" ]; then
    # Reproducible-build / F-Droid mode: stop after zipalign; the packager signs the APK itself.
    echo
    echo "Built (unsigned, zipaligned): $(pwd)/build/aligned.apk"
    exit 0
fi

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
