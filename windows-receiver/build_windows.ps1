$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
Push-Location $Root

try {
    New-Item -ItemType Directory -Force -Path "build" | Out-Null
    python -c "from isekaicast_win.icon_utils import generate_ico_file; generate_ico_file('build/app_icon.ico')"

    python -m PyInstaller `
        --noconfirm `
        --clean `
        --windowed `
        --onedir `
        --name IsekaiCast-Windows `
        --icon build/app_icon.ico `
        --collect-submodules zeroconf `
        --hidden-import zeroconf._utils.ipaddress `
        --hidden-import zeroconf._handlers.answers `
        --hidden-import win32file `
        --hidden-import win32event `
        --hidden-import win32api `
        --hidden-import win32gui `
        --hidden-import win32process `
        --hidden-import win32con `
        --hidden-import pywintypes `
        --exclude-module PySide6.QtWebEngineCore `
        --exclude-module PySide6.QtWebEngineWidgets `
        --exclude-module PySide6.QtWebEngineQuick `
        --exclude-module PySide6.QtPdf `
        --exclude-module PySide6.Qt3DCore `
        --exclude-module PySide6.QtQuick `
        --exclude-module PySide6.QtQml `
        run.py
    if ($LASTEXITCODE -ne 0) {
        throw "PyInstaller failed with exit code $LASTEXITCODE"
    }

    $ZipPath = Join-Path $Root "dist\IsekaiCast-Windows-v1.0.7-x64.zip"
    if (Test-Path $ZipPath) {
        Remove-Item $ZipPath -Force
    }
    Compress-Archive -Path (Join-Path $Root "dist\IsekaiCast-Windows\*") -DestinationPath $ZipPath
    Write-Host "Packaged successfully: $ZipPath"
}
finally {
    Pop-Location
}
