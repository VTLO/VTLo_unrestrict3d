@echo off
rem Builds dist\VTLo_unrestrict3d\VTLo_unrestrict3d.exe (portable folder).
cd /d "%~dp0"
python -m venv .venv-build || exit /b 1
.venv-build\Scripts\python -m pip install -r requirements.txt pyinstaller || exit /b 1
.venv-build\Scripts\pyinstaller --noconfirm --windowed --name VTLo_unrestrict3d --icon icon.ico ^
  --add-data "ui;ui" --add-data "icon.png;." --collect-all litert_lm --collect-all webview app.py || exit /b 1
echo Done: dist\VTLo_unrestrict3d\VTLo_unrestrict3d.exe
