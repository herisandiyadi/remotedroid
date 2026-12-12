@echo off
setlocal
cd /d "%~dp0"
title RemoteDroid Host

echo ============================================
echo   RemoteDroid Host
echo ============================================
echo.

where py >nul 2>nul
if not errorlevel 1 (
    echo [OK] Python ditemukan ^(py^).
    py -3 serve.py
    goto :server_stopped
)

where python >nul 2>nul
if not errorlevel 1 (
    echo [OK] Python ditemukan ^(python^).
    python serve.py
    goto :server_stopped
)

if exist "python\python.exe" (
    echo [OK] Menggunakan Python portable.
    "python\python.exe" serve.py
    goto :server_stopped
)

echo [INFO] Python belum ada. Mengunduh Python portable...
set "PYVER=3.12.4"
set "PYZIP=python-embed.zip"
set "PYURL=https://www.python.org/ftp/python/%PYVER%/python-%PYVER%-embed-amd64.zip"

powershell.exe -NoLogo -NoProfile -ExecutionPolicy Bypass -Command "try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12; Invoke-WebRequest -UseBasicParsing -Uri '%PYURL%' -OutFile '%PYZIP%'; exit 0 } catch { Write-Host ('Gagal mengunduh: ' + $_.Exception.Message); exit 1 }"
if errorlevel 1 goto :download_failed
if not exist "%PYZIP%" goto :download_failed

echo [INFO] Mengekstrak Python...
powershell.exe -NoLogo -NoProfile -ExecutionPolicy Bypass -Command "try { Expand-Archive -LiteralPath '%PYZIP%' -DestinationPath 'python' -Force; exit 0 } catch { Write-Host ('Gagal mengekstrak: ' + $_.Exception.Message); exit 1 }"
if errorlevel 1 goto :extract_failed
if not exist "python\python.exe" goto :extract_failed

del /q "%PYZIP%" >nul 2>nul
echo [OK] Python portable siap.
echo [INFO] Menjalankan RemoteDroid...
"python\python.exe" serve.py
goto :server_stopped

:download_failed
echo.
echo [GAGAL] Python tidak dapat diunduh.
echo Periksa internet atau instal dari https://www.python.org/downloads/
goto :failed

:extract_failed
echo.
echo [GAGAL] Python tidak dapat diekstrak.
echo Hapus folder python jika ada, lalu jalankan file ini lagi.
goto :failed

:server_stopped
echo.
echo RemoteDroid berhenti atau gagal dijalankan.
echo Periksa pesan di atas.
pause
exit /b 0

:failed
echo.
echo Jendela ini tidak akan tertutup otomatis.
pause
exit /b 1
