# Diktuj pro Windows 11 – instalace (spouštěj přes install.cmd)
# Nainstaluje Python 3.12, ffmpeg a Ollama (přes winget), Python prostředí s faster-whisper,
# modely, pravidlo firewallu, zástupce v nabídce Start a spouštění po přihlášení.
$ErrorActionPreference = "Continue"
$ProgressPreference = "SilentlyContinue"
$Here = Split-Path -Parent $MyInvocation.MyCommand.Path
$Data = Join-Path $env:LOCALAPPDATA "diktuj"
$App = Join-Path $Data "app"
$Venv = Join-Path $Data "venv"
$VenvPy = Join-Path $Venv "Scripts\python.exe"
$VenvPyw = Join-Path $Venv "Scripts\pythonw.exe"
$Port = 8765
$OllamaModel = "gemma3:4b-it-qat"

function Step($text) { Write-Host ""; Write-Host "== $text" -ForegroundColor Yellow }
function Ok($text) { Write-Host "   $text" -ForegroundColor Green }
function Fail($text) {
    Write-Host ""; Write-Host "CHYBA: $text" -ForegroundColor Red
    Write-Host "Instalace se zastavila. Oprav problém a spusť install.cmd znovu (hotové kroky se přeskočí)."
    exit 1
}
function Refresh-Path {
    $env:Path = [Environment]::GetEnvironmentVariable("Path", "Machine") + ";" + [Environment]::GetEnvironmentVariable("Path", "User")
}
function Winget-Install($id) {
    # --source winget: bez Microsoft Storu (ten na některých počítačích hlásí chybu zdroje msstore)
    winget install -e --id $id --source winget --accept-package-agreements --accept-source-agreements --silent --scope user
    if ($LASTEXITCODE -ne 0) {  # některé balíčky nemají instalaci jen pro uživatele
        winget install -e --id $id --source winget --accept-package-agreements --accept-source-agreements --silent
    }
    Refresh-Path
}

Write-Host "Diktuj pro Windows 11 – instalace" -ForegroundColor Cyan
Write-Host "Potrvá to asi 10–20 minut (stahuje se cca 5 GB: Python balíčky, model Whisper a model pro úpravu textu)."

if (-not (Test-Path (Join-Path $Here "diktuj_win.py")) -or -not (Test-Path (Join-Path $Here "diktuj_lokal.py"))) {
    Fail "Vedle install.cmd chybí diktuj_win.py nebo diktuj_lokal.py – rozbal celý zip."
}
if (-not (Get-Command winget -ErrorAction SilentlyContinue)) {
    Fail "Chybí winget. Nainstaluj z Microsoft Store aplikaci 'Instalační služba aplikací' (App Installer)."
}

# --------------------------------------------------------------------------- 1) Python
Step "1/8  Python 3.12"
$PyExe = @(
    (Join-Path $env:LOCALAPPDATA "Programs\Python\Python312\python.exe"),
    "C:\Program Files\Python312\python.exe"
) | Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $PyExe) {
    Winget-Install "Python.Python.3.12"
    $PyExe = @(
        (Join-Path $env:LOCALAPPDATA "Programs\Python\Python312\python.exe"),
        "C:\Program Files\Python312\python.exe"
    ) | Where-Object { Test-Path $_ } | Select-Object -First 1
}
if (-not $PyExe -and (Get-Command py -ErrorAction SilentlyContinue)) {
    $PyExe = (& py -3.12 -c "import sys; print(sys.executable)" | Select-Object -First 1)
}
if (-not $PyExe -or -not (Test-Path $PyExe)) { Fail "Python 3.12 se nepodařilo nainstalovat." }
Ok "Python: $PyExe"

# --------------------------------------------------------------------------- 2) ffmpeg
Step "2/8  ffmpeg (dekódování zvuku)"
if (-not (Get-Command ffmpeg -ErrorAction SilentlyContinue)) { Winget-Install "Gyan.FFmpeg" }
if (-not (Get-Command ffmpeg -ErrorAction SilentlyContinue)) {
    $links = Join-Path $env:LOCALAPPDATA "Microsoft\WinGet\Links"
    if (Test-Path (Join-Path $links "ffmpeg.exe")) { $env:Path = "$links;$env:Path" }
}
if (-not (Get-Command ffmpeg -ErrorAction SilentlyContinue)) { Fail "ffmpeg se nepodařilo nainstalovat." }
Ok "ffmpeg: $((Get-Command ffmpeg).Source)"

# --------------------------------------------------------------------------- 3) Ollama
Step "3/8  Ollama (úprava textu a shrnutí)"
$OllamaExe = Join-Path $env:LOCALAPPDATA "Programs\Ollama\ollama.exe"
if (-not (Test-Path $OllamaExe) -and -not (Get-Command ollama -ErrorAction SilentlyContinue)) { Winget-Install "Ollama.Ollama" }
if (-not (Test-Path $OllamaExe)) {
    $cmd = Get-Command ollama -ErrorAction SilentlyContinue
    if ($cmd) { $OllamaExe = $cmd.Source } else { Fail "Ollama se nepodařilo nainstalovat." }
}
function Ollama-Up {
    try { Invoke-WebRequest "http://127.0.0.1:11434/api/tags" -UseBasicParsing -TimeoutSec 2 -ErrorAction Stop | Out-Null; return $true } catch { return $false }
}
if (-not (Ollama-Up)) {
    $tray = Join-Path (Split-Path $OllamaExe) "ollama app.exe"
    if (Test-Path $tray) { Start-Process $tray } else { Start-Process $OllamaExe -ArgumentList "serve" -WindowStyle Hidden }
    for ($i = 0; $i -lt 30 -and -not (Ollama-Up); $i++) { Start-Sleep 2 }
}
if (-not (Ollama-Up)) { Fail "Ollama se nespustila. Spusť ji z nabídky Start a zkus to znovu." }
Ok "Ollama běží"

# --------------------------------------------------------------------------- 4) Python prostředí
Step "4/8  Python prostředí a knihovny (faster-whisper, sherpa-onnx…)"
if (-not (Test-Path $VenvPy)) { & $PyExe -m venv $Venv }
if (-not (Test-Path $VenvPy)) { Fail "Nepodařilo se vytvořit prostředí v $Venv." }
& $VenvPy -m pip install --upgrade pip --quiet
& $VenvPy -m pip install --upgrade faster-whisper sherpa-onnx numpy pystray pillow psutil
if ($LASTEXITCODE -ne 0) { Fail "Instalace knihoven přes pip selhala (viz výpis výše)." }
Ok "Knihovny nainstalované"

# --------------------------------------------------------------------------- 5) aplikace
Step "5/8  Kopíruji aplikaci do $App"
Get-CimInstance Win32_Process -Filter "Name='pythonw.exe' OR Name='python.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -like "*diktuj_win.py*" } |
    ForEach-Object { Invoke-CimMethod -InputObject $_ -MethodName Terminate | Out-Null }
New-Item -ItemType Directory -Force -Path $App | Out-Null
Copy-Item (Join-Path $Here "diktuj_win.py"), (Join-Path $Here "diktuj_lokal.py") -Destination $App -Force
foreach ($f in "README_WINDOWS.md", "uninstall.cmd", "uninstall.ps1") {
    if (Test-Path (Join-Path $Here $f)) { Copy-Item (Join-Path $Here $f) -Destination $App -Force }
}
Ok "Hotovo"

# --------------------------------------------------------------------------- 6) modely
Step "6/8  Modely (rozlišení mluvčích, Whisper large-v3-turbo, $OllamaModel)"
& $VenvPy (Join-Path $App "diktuj_lokal.py") setup-diarization
if ($LASTEXITCODE -ne 0) { Fail "Stažení modelů pro rozlišení mluvčích selhalo." }
& $VenvPy -c "from faster_whisper import WhisperModel; WhisperModel('large-v3-turbo', device='cpu', compute_type='int8'); print('Whisper large-v3-turbo OK')"
if ($LASTEXITCODE -ne 0) { Fail "Stažení modelu Whisper selhalo." }
& $OllamaExe pull $OllamaModel
if ($LASTEXITCODE -ne 0) { Fail "Stažení modelu $OllamaModel selhalo." }
Ok "Modely připravené"

# --------------------------------------------------------------------------- 7) firewall a síť
Step "7/8  Firewall: povolit telefonu přístup (port $Port, jen soukromé sítě)"
$public = Get-NetConnectionProfile -ErrorAction SilentlyContinue | Where-Object { $_.NetworkCategory -eq "Public" }
$makePrivate = $false
if ($public) {
    Write-Host "   Síť '$($public[0].Name)' je nastavená jako VEŘEJNÁ – v ní Windows telefon nepustí." -ForegroundColor Yellow
    $ans = Read-Host "   Je to tvoje domácí síť a mám ji přepnout na SOUKROMOU? (a/n)"
    $makePrivate = $ans -match "^(a|ano|y|yes)$"
}
$admin = @"
netsh advfirewall firewall delete rule name="Diktuj TCP" | Out-Null
netsh advfirewall firewall delete rule name="Diktuj UDP" | Out-Null
netsh advfirewall firewall add rule name="Diktuj TCP" dir=in action=allow protocol=TCP localport=$Port profile=private,domain | Out-Null
netsh advfirewall firewall add rule name="Diktuj UDP" dir=in action=allow protocol=UDP localport=$Port profile=private,domain | Out-Null
"@
if ($makePrivate) {
    $admin += "`nGet-NetConnectionProfile | Where-Object { `$_.NetworkCategory -eq 'Public' } | Set-NetConnectionProfile -NetworkCategory Private"
}
$encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($admin))
Write-Host "   Windows se zeptá na oprávnění správce – potvrď Ano."
try {
    Start-Process powershell -Verb RunAs -Wait -WindowStyle Hidden -ArgumentList "-NoProfile", "-EncodedCommand", $encoded -ErrorAction Stop
    Ok "Pravidla firewallu přidána"
} catch {
    Write-Host "   Oprávnění správce nebylo uděleno – pravidla firewallu NEJSOU přidaná." -ForegroundColor Yellow
    Write-Host "   Při prvním spuštění Diktuj se Windows zeptá samo – povol přístup pro soukromé sítě."
}

# --------------------------------------------------------------------------- 8) zástupce a spuštění
Step "8/8  Zástupce v nabídce Start, spouštění po přihlášení"
$lnk = Join-Path ([Environment]::GetFolderPath("Programs")) "Diktuj.lnk"
$ws = New-Object -ComObject WScript.Shell
$sc = $ws.CreateShortcut($lnk)
$sc.TargetPath = $VenvPyw
$sc.Arguments = "`"$(Join-Path $App 'diktuj_win.py')`""
$sc.WorkingDirectory = $App
$sc.Description = "Diktuj – příjem nahrávek z telefonu a přepis"
$sc.Save()
Set-ItemProperty -Path "HKCU:\Software\Microsoft\Windows\CurrentVersion\Run" -Name "Diktuj" `
    -Value "`"$VenvPyw`" `"$(Join-Path $App 'diktuj_win.py')`""
Start-Process $VenvPyw -ArgumentList "`"$(Join-Path $App 'diktuj_win.py')`"" -WorkingDirectory $App
Ok "Diktuj běží – ikona je vedle hodin (případně pod šipkou ^)"

Write-Host ""
Write-Host "HOTOVO." -ForegroundColor Cyan
Write-Host "Otevřelo se okno s tokenem. V telefonu: Diktuj → Najít v síti → klepni na tento počítač → vlož token."
Write-Host "Přepisy najdeš v: $env:USERPROFILE\Diktovani\_prepsane"
