@echo off
rem VTLo_unrestrict3d for Windows - run from source (needs Python 3.10+ from python.org, "Add to PATH" ticked).
cd /d "%~dp0"
if not exist .venv\Scripts\python.exe (
  echo First start: installing components, one time only...
  python -m venv .venv || (echo Python not found. Install it from https://www.python.org/downloads/ & pause & exit /b 1)
  .venv\Scripts\python -m pip install --upgrade pip >nul
  .venv\Scripts\python -m pip install -r requirements.txt || (echo Install failed. & pause & exit /b 1)
)
start "" .venv\Scripts\pythonw.exe app.py
