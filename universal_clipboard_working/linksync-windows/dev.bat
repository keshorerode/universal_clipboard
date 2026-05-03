@echo off
set "PATH=%PATH%;C:\Users\kesho\.cargo\bin"
set "VCVARS=C:\Program Files (x86)\Microsoft Visual Studio\2022\BuildTools\VC\Auxiliary\Build\vcvars64.bat"

if not exist "%VCVARS%" (
    set "VCVARS=C:\Program Files\Microsoft Visual Studio\2022\Community\VC\Auxiliary\Build\vcvars64.bat"
)

if not exist "%VCVARS%" (
    echo [ERROR] Visual Studio vcvars64.bat not found. Please ensure Build Tools or VS Community is installed.
    pause
    exit /b 1
)

echo [INFO] Initializing MSVC Developer Environment...
call "%VCVARS%"

echo [INFO] Launching LinkSync Tauri Dev Server...
npm run tauri dev
