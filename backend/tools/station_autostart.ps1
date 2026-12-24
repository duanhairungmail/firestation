# Register the installed copy for the current user's interactive Windows logon.
$ErrorActionPreference = 'Stop'
$folder = Join-Path $env:LOCALAPPDATA 'Firestation\production'
$manager = Join-Path $folder 'windows_station.py'
$startup = [Environment]::GetFolderPath('Startup')
$path = Join-Path $startup 'Firestation-Production.lnk'
$python = (Get-Command python.exe -CommandType Application | Select-Object -First 1).Source
$pythonw = Join-Path (Split-Path -Parent $python) 'pythonw.exe'
foreach ($file in @($manager, $pythonw, (Join-Path $folder 'instance.json'))) {
    if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw "Missing $file" }
}
$shell = New-Object -ComObject WScript.Shell
$link = $shell.CreateShortcut($path)
$arguments = "-I -B -X utf8 `"$manager`" serve"
if (Test-Path -LiteralPath $path) {
    if ($link.TargetPath -ne $pythonw -or $link.Arguments -ne $arguments -or $link.WorkingDirectory -ne $folder) {
        throw "Existing shortcut differs. Refusing to overwrite $path"
    }
} else {
    $link.TargetPath = $pythonw
    $link.WorkingDirectory = $folder
    $link.Arguments = $arguments
    $link.Description = 'Firestation production - local MySQL and station'
    $link.Save()
}
$shell.CreateShortcut($path) | Select-Object FullName, TargetPath, Arguments, WorkingDirectory
