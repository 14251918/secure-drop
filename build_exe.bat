@echo off
rem Сборка SecureDrop.exe в чистом окружении: в exe попадают только нужные библиотеки.
setlocal
cd /d "%~dp0"
if not exist .build-venv (
  python -m venv .build-venv || goto :err
)
call .build-venv\Scripts\activate.bat || goto :err
python -m pip install --upgrade pip pyinstaller cryptography qrcode || goto :err
python -m PyInstaller --noconfirm --clean SecureDrop.spec || goto :err
echo.
echo Done: dist\SecureDrop.exe
pause
exit /b 0
:err
echo.
echo Build failed.
pause
exit /b 1
