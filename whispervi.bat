@echo off
call "%~dp0gradlew.bat" -q -p "%~dp0." -PcliOnly :cli:installDist || exit /b 1
call "%~dp0cli\build\install\whispervi\bin\whispervi.bat" %*
