#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."

if [ ! -x "tools/.venv/bin/pip" ]; then
    rm -rf tools/.venv
    echo "Creating Python virtual environment in tools/.venv..."
    if ! python3 -m venv tools/.venv 2>/dev/null; then
        rm -rf tools/.venv
        python3 -m venv --without-pip tools/.venv
        curl -fsSL https://bootstrap.pypa.io/get-pip.py -o /tmp/get-pip.py
        tools/.venv/bin/python /tmp/get-pip.py
        rm -f /tmp/get-pip.py
    fi
fi

VENV_PIP="tools/.venv/bin/pip"
VENV_PY="tools/.venv/bin/python"

"$VENV_PIP" install --upgrade pip
# Use PyTorch CUDA 12.6 wheel index (full Turing sm_75 GTX 1650 Ti support + compatible with CUDA 13.0 driver)
"$VENV_PIP" install torch torchvision --index-url https://download.pytorch.org/whl/cu126
"$VENV_PIP" install numpy pillow onnxruntime opencv-python-headless
"$VENV_PIP" install ultralytics --extra-index-url https://download.pytorch.org/whl/cu126

"$VENV_PY" -c "import torch, numpy, PIL, onnxruntime, cv2, ultralytics; print('PyTorch:', torch.__version__, 'CUDA:', torch.cuda.is_available(), torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'CPU', 'Ultralytics:', ultralytics.__version__)"
