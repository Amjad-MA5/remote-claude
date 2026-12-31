@echo off
rem Double-click to turn off starting by itself, and stop the bridge.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0autostart.ps1" off
pause
