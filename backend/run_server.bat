@echo off
setlocal
cd /d "%~dp0"
where py >nul 2>nul
if %errorlevel%==0 (set PY=py) else (set PY=python)
if not exist .venv (
  echo Creating Python virtual environment...
  %PY% -m venv .venv
  if errorlevel 1 (
    echo Failed to create virtual environment. Make sure Python 3 is installed.
    pause
    exit /b 1
  )
)
call .venv\Scripts\activate.bat

rem Only touch the network / pip when required packages are not already installed.
rem This allows PhotoSync to start completely offline on local Wi-Fi or hotspots.
python -c "import fastapi, uvicorn, qrcode; from multipart.multipart import parse_options_header" >nul 2>&1
if errorlevel 1 (
  echo Installing PHOTOSYNC dependencies ^(one-time setup; internet needed only if missing^)...
  python -m pip uninstall -y multipart >nul 2>&1
  python -m pip install -r requirements.txt
  if errorlevel 1 (
    echo Failed to install dependencies. Connect to the internet once to finish setup.
    pause
    exit /b 1
  )
)

echo.
echo Configuring PHOTOSYNC private-LAN firewall rules...
net session >nul 2>&1
if %errorlevel%==0 (
  netsh advfirewall firewall delete rule name="PhotoSync TCP 8000" >nul 2>&1
  netsh advfirewall firewall add rule name="PhotoSync TCP 8000" dir=in action=allow protocol=TCP localport=8000 profile=private >nul
  netsh advfirewall firewall delete rule name="PhotoSync UDP 8001" >nul 2>&1
  netsh advfirewall firewall add rule name="PhotoSync UDP 8001" dir=in action=allow protocol=UDP localport=8001 profile=private >nul
  echo Private-LAN firewall rules ready.
) else (
  echo WARNING: Administrator permission is required to add Windows Firewall rules.
  echo If phones cannot reach this PC, run this BAT file once as Administrator.
)

echo.
echo PHOTOSYNC server starting on port 8000 ^(offline LAN / hotspot ready^)...
echo Keep this window open while using the app.
python -m uvicorn main:app --host 0.0.0.0 --port 8000
pause
