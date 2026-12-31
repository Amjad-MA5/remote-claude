@echo off
rem Double-click to turn on starting the bridge, without a window, when you sign in.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0autostart.ps1" on
pause
