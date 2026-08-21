@echo off
setlocal
cd /d "%~dp0dashboard"

set LOCAL_BACKUP_ONLY=true
set BACKUP_PC_NAME=%COMPUTERNAME%
set PORT=3000

echo ========================================
echo AI Smart Schedule - LAN media backup PC
echo ========================================
echo Keep this window open while the phone backs up.
echo The pairing key is printed by the server below.
echo Stop with Ctrl+C.
echo.

call npm start
endlocal
