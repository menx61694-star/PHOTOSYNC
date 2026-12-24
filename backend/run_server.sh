#!/usr/bin/env bash
set -e
cd "$(dirname "$0")"
PYTHON_BIN="python3"
command -v python3 >/dev/null 2>&1 || PYTHON_BIN="python"
if [ ! -d .venv ]; then
  echo "Creating Python virtual environment..."
  "$PYTHON_BIN" -m venv .venv
fi
source .venv/bin/activate
# Skip pip/network entirely once dependencies are installed (100% offline LAN ready).
if ! python -c "import fastapi, uvicorn, qrcode; from multipart.multipart import parse_options_header" >/dev/null 2>&1; then
  echo "Installing PHOTOSYNC dependencies (one-time setup; internet needed only if missing)..."
  python -m pip uninstall -y multipart >/dev/null 2>&1 || true
  python -m pip install -r requirements.txt
fi
echo "PHOTOSYNC server starting on port 8000 (offline LAN / hotspot ready)..."
python -m uvicorn main:app --host 0.0.0.0 --port 8000
