$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem
$root = Split-Path $PSScriptRoot -Parent
foreach ($platform in 'windows', 'kylin') {
    $file = Join-Path $root "backend/target/$platform/firestation-$platform.jar"
    $archive = [IO.Compression.ZipFile]::OpenRead($file)
    try {
        $entries = $archive.Entries.FullName
        $drivers = @($entries | Where-Object { $_ -match '/(mysql-connector-j|opengauss-jdbc)-.*\.jar$' })
        $expected = if ($platform -eq 'windows') { 'mysql-connector-j' } else { 'opengauss-jdbc' }
        $forbidden = if ($platform -eq 'windows') { 'opengauss' } else { 'mysql' }
        if ($drivers.Count -ne 1 -or $drivers[0] -notmatch $expected -or ($entries -match $forbidden)) {
            throw "Unexpected database resources in $file"
        }
        $reader = [IO.StreamReader]::new($archive.GetEntry('BOOT-INF/classes/platform.properties').Open())
        try { $config = $reader.ReadToEnd() } finally { $reader.Dispose() }
        if ($config -notmatch "(?m)^platform=$platform\s*$" -or $config -match $forbidden) {
            throw "Wrong platform configuration in $file"
        }
        # Java 21 class file major version = 65.
        $stream = $archive.GetEntry('BOOT-INF/classes/local/firestation/FireStationApplication.class').Open()
        try {
            $header = [byte[]]::new(8)
            $stream.ReadExactly($header, 0, 8)
            if ($header[6] -ne 0 -or $header[7] -ne 65) { throw "Unexpected bytecode in $file" }
        } finally { $stream.Dispose() }
        $static = 'BOOT-INF/classes/static/'
        if ($entries -notcontains "${static}index.html" -or !($entries -like "${static}assets/*.js")) {
            throw "Missing UI in $file"
        }
        Write-Output "$platform OK - Java 21, UI, $drivers"
    } finally { $archive.Dispose() }
}
