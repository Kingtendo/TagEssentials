# Builds mod_host.cpp and tests a Release build of TagEssentialsMod.dll with it.
# Needs what the project itself needs: Visual Studio 2022 with C++ and JAVA_HOME.
param(
    [string]$Dll = (Join-Path $PSScriptRoot "..\..\x64\Release\TagEssentialsMod.dll")
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path -LiteralPath $Dll -PathType Leaf)) {
    throw "Build TagEssentialsMod in Release for x64 first. Not found: $Dll"
}
$Dll = (Resolve-Path -LiteralPath $Dll).Path
if (-not $env:JAVA_HOME) { throw "Set JAVA_HOME to a JDK." }
$jvm = Join-Path $env:JAVA_HOME "bin\server\jvm.dll"
if (-not (Test-Path -LiteralPath $jvm -PathType Leaf)) { throw "JAVA_HOME has no bin\server\jvm.dll." }

$vswhere = Join-Path ${env:ProgramFiles(x86)} "Microsoft Visual Studio\Installer\vswhere.exe"
$visualStudio = & $vswhere -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
if (-not $visualStudio) { throw "Visual Studio with Desktop development with C++ was not found." }

# obj\ is ignored by Git.
$output = Join-Path $PSScriptRoot "..\..\obj\mod-host"
New-Item -ItemType Directory -Force -Path $output | Out-Null
$output = (Resolve-Path -LiteralPath $output).Path
$source = Join-Path $PSScriptRoot "mod_host.cpp"
$build = Join-Path $output "build.cmd"
@(
    "@echo off"
    "call `"$visualStudio\VC\Auxiliary\Build\vcvars64.bat`" >nul 2>nul || exit /b 1"
    "cl /nologo /std:c++17 /EHsc /W4 /WX /O2 `"/I$env:JAVA_HOME\include`" `"/I$env:JAVA_HOME\include\win32`" `"/Fo$output\\`" `"/Fe$output\mod_host.exe`" `"$source`""
) | Set-Content -LiteralPath $build -Encoding ascii
& $env:ComSpec /d /c "`"$build`""
if ($LASTEXITCODE -ne 0) { throw "mod_host.cpp did not build." }

& (Join-Path $output "mod_host.exe") $Dll $jvm
exit $LASTEXITCODE
