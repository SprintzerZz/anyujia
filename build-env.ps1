# Switches the current PowerShell session to JDK 17 for building box-im.
# Dot-source it so the change stays in your session:  . .\build-env.ps1
# Set BOX_IM_JDK17 to use a JDK 17 installed somewhere else.

$jdk = if ($env:BOX_IM_JDK17) { $env:BOX_IM_JDK17 } else { 'D:\DownLoad\Java\JDK17_temurin\jdk-17.0.20+8' }

if (-not (Test-Path (Join-Path $jdk 'bin\java.exe'))) {
    Write-Error "JDK 17 not found at '$jdk'. Set BOX_IM_JDK17 to your JDK 17 directory."
    return
}

$env:JAVA_HOME = $jdk
# Drop other JDK bin directories so java/javac resolve to JDK 17.
$env:Path = (@("$jdk\bin") + ($env:Path -split ';' | Where-Object { $_ -and $_ -notmatch '\\(jdk|java)[^\\]*\\bin\\?$' -and $_ -notmatch 'Oracle\\Java\\javapath' })) -join ';'

Write-Host "JAVA_HOME = $env:JAVA_HOME"
& java -version 2>&1 | ForEach-Object { "$_" }
