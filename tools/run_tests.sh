#!/usr/bin/env bash
# Reference & unit test suite:
#   - Full mode (default): generates fixtures with brother_ql (Python) and compares
#     the Java encoder byte-for-byte + runs all pure-Java JVM suites.
#   - Fast mode (--jvm-only): skips Python fixture generation and runs all standalone
#     pure-Java JVM suites (zero Python dependencies required).
set -euo pipefail
cd "$(dirname "$0")/.."

JVM_ONLY=0
for arg in "$@"; do
    case "$arg" in
        --jvm-only) JVM_ONLY=1 ;;
        -h|--help)
            echo "Usage: $0 [--jvm-only]"
            exit 0
            ;;
        *)
            echo "Unknown option: $arg" >&2
            exit 2
            ;;
    esac
done

PYTHON_BIN="python3"
if [ -x "tools/.venv/bin/python" ]; then
    PYTHON_BIN="tools/.venv/bin/python"
elif [ -x ".venv/bin/python" ]; then
    PYTHON_BIN=".venv/bin/python"
fi

if [ "$JVM_ONLY" -eq 0 ]; then
    echo "[1/4] Python dependencies (brother_ql, Pillow) ..."
    if ! "$PYTHON_BIN" -c "import PIL, brother_ql" >/dev/null 2>&1; then
        "$PYTHON_BIN" -m pip install --quiet \
            "brother_ql @ https://github.com/pklaus/brother_ql/archive/refs/heads/master.zip" \
            pillow 2>/dev/null || \
        "$PYTHON_BIN" -m pip install --quiet --break-system-packages \
            "brother_ql @ https://github.com/pklaus/brother_ql/archive/refs/heads/master.zip" \
            pillow || {
            echo "ERROR: Could not install Python deps (brother_ql, pillow). Use --jvm-only or create tools/.venv." >&2
            exit 1
        }
    fi

    echo "[2/4] Generating fixtures and reference data ..."
    rm -rf tests/fixtures
    "$PYTHON_BIN" tools/make_fixtures.py tests/fixtures
else
    echo "[1/2] Skipping Python fixtures (--jvm-only) ..."
fi

echo "Compiling pure-Java core & tests ..."
rm -rf build/test
mkdir -p build/test

CORE_JAVA=(
    src/org/qlprint/BrotherRaster.java
    src/org/qlprint/QlProtocol.java
    src/org/qlprint/QlTelemetry.java
    src/org/qlprint/QlSymbology.java
    src/org/qlprint/QlHalftone.java
    src/org/qlprint/QlLayout.java
    src/org/qlprint/QlMdns.java
    src/org/qlprint/QlLabelNet.java
    src/org/qlprint/QlBarcodeGen.java
)

javac -encoding UTF-8 -source 8 -target 8 -Xlint:all,-options -Werror \
    -d build/test "${CORE_JAVA[@]}"

javac -encoding UTF-8 -source 8 -target 8 -cp build/test -d build/test \
    tools/TestRaster.java \
    tests/TestRotate.java tests/TestEncode.java tests/TestBlocks.java \
    tests/TestStatus.java tests/TestMdns.java tests/TestDitherAndCut.java \
    tests/TestAdaptiveAndRed.java tests/TestTranslationsAndFit.java \
    tests/TestLabelNet.java tests/TestBarcodeGen.java

echo "Running JVM test suites ..."
java -cp build/test TestRotate
if [ "$JVM_ONLY" -eq 0 ] && [ -d tests/fixtures ]; then
    java -cp build/test TestEncode tests/fixtures
    java -cp build/test TestBlocks tests/fixtures/rowink_synthetic.csv
else
    java -cp build/test TestBlocks
fi
java -cp build/test TestStatus
java -cp build/test TestMdns
java -cp build/test TestDitherAndCut
java -cp build/test TestAdaptiveAndRed
java -cp build/test TestTranslationsAndFit
java -cp build/test TestLabelNet
java -cp build/test TestBarcodeGen

echo
if [ "$JVM_ONLY" -eq 0 ]; then
    echo "ALL REFERENCE & JVM TESTS PASSED."
else
    echo "ALL JVM UNIT TESTS PASSED (--jvm-only)."
fi
