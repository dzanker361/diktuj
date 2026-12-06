# Diktuj pro Windows 11 – odinstalace (spouštěj přes uninstall.cmd)
$ErrorActionPreference = "Continue"
$Data = Join-Path $env:LOCALAPPDATA "diktuj"
Write-Host "Diktuj – odinstalace" -ForegroundColor Cyan

Get-CimInstance Win32_Process -Filter "Name='pythonw.exe' OR Name='python.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -like "*diktuj_win.py*" -or $_.CommandLine -like "*diktuj_lokal.py*" } |
    ForEach-Object { Invoke-CimMethod -InputObject $_ -MethodName Terminate | Out-Null }
Remove-ItemProperty -Path "HKCU:\Software\Microsoft\Windows\CurrentVersion\Run" -Name "Diktuj" -ErrorAction SilentlyContinue
Remove-Item (Join-Path ([Environment]::GetFolderPath("Programs")) "Diktuj.lnk") -ErrorAction SilentlyContinue

$admin = 'netsh advfirewall firewall delete rule name="Diktuj TCP" | Out-Null; netsh advfirewall firewall delete rule name="Diktuj UDP" | Out-Null'
$encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($admin))
try { Start-Process powershell -Verb RunAs -Wait -WindowStyle Hidden -ArgumentList "-NoProfile", "-EncodedCommand", $encoded -ErrorAction Stop } catch {}

$ans = Read-Host "Smazat i aplikaci, Python prostředí, modely a přijaté nahrávky v $Data ? (a/n)"
if ($ans -match "^(a|ano|y|yes)$") {
    Remove-Item $Data -Recurse -Force -ErrorAction SilentlyContinue
    Remove-Item (Join-Path $env:APPDATA "diktuj") -Recurse -Force -ErrorAction SilentlyContinue
}
Write-Host ""
Write-Host "Hotovo. Přepisy v $env:USERPROFILE\Diktovani zůstaly."
Write-Host "Python, ffmpeg a Ollama případně odinstaluj přes Nastavení → Aplikace."
