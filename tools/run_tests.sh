#!/bin/sh
# Reference test suite: generates fixtures with brother_ql (Python) and compares
# the Java encoder byte-for-byte. Requires JDK 11+ and Python 3 with pip.
set -e
cd "$(dirname "$0")/.."

echo "[1/4] Python dependencies (brother_ql, Pillow) ..."
python3 -m pip install --quiet \
    "brother_ql @ https://github.com/pklaus/brother_ql/archive/refs/heads/master.zip" \
    pillow 2>/dev/null || \
python3 -m pip install --quiet --break-system-packages \
    "brother_ql @ https://github.com/pklaus/brother_ql/archive/refs/heads/master.zip" \
    pillow

echo "[2/4] Generating fixtures and reference data ..."
rm -rf tests/fixtures
python3 tools/make_fixtures.py tests/fixtures

echo "[3/4] Compiling Java ..."
rm -rf build/test
mkdir -p build/test
javac -encoding UTF-8 -d build/test \
    src/org/qlprint/BrotherRaster.java src/org/qlprint/QlMdns.java \
    tools/TestRaster.java \
    tests/TestRotate.java tests/TestEncode.java tests/TestBlocks.java \
    tests/TestStatus.java tests/TestMdns.java tests/TestDitherAndCut.java \
    tests/TestAdaptiveAndRed.java tests/TestTranslationsAndFit.java

echo "[4/4] Running tests ..."
java -cp build/test TestRotate
java -cp build/test TestEncode tests/fixtures
java -cp build/test TestBlocks tests/fixtures/rowink_synthetic.csv
java -cp build/test TestStatus
java -cp build/test TestMdns
java -cp build/test TestDitherAndCut
java -cp build/test TestAdaptiveAndRed
java -cp build/test TestTranslationsAndFit

echo
echo "ALL REFERENCE TESTS PASSED."
