; Diktuj pro Windows – instalátor (Inno Setup 6). Sestavuje GitHub Actions (.github/workflows/build.yml).
; Instaluje jen pro aktuálního uživatele (bez práv správce): přibalený Python s knihovnami, ffmpeg a aplikaci.
; Ollamu, modely a pravidlo firewallu obstará průvodce „Příprava“ při prvním spuštění aplikace.

#ifndef AppVer
  #define AppVer "2.2"
#endif

[Setup]
AppId={{6F2B8C1E-4D7A-4E0B-9C61-2A5F0D8E7B13}
AppName=Diktuj
AppVersion={#AppVer}
AppPublisher=Diktuj
DefaultDirName={localappdata}\Programs\Diktuj
DefaultGroupName=Diktuj
DisableProgramGroupPage=yes
DisableDirPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
OutputDir=dist
OutputBaseFilename=DiktujSetup
SetupIconFile=diktuj.ico
UninstallDisplayIcon={app}\diktuj.ico
UninstallDisplayName=Diktuj
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
ShowLanguageDialog=yes
CloseApplications=yes
RestartApplications=no

[Languages]
Name: "cs"; MessagesFile: "compiler:Languages\Czech.isl"
Name: "ru"; MessagesFile: "compiler:Languages\Russian.isl"

[CustomMessages]
cs.DesktopIcon=Vytvořit zástupce na ploše
ru.DesktopIcon=Создать ярлык на рабочем столе
cs.LaunchApp=Spustit Diktuj (pak proběhne příprava – stažení modelů)
ru.LaunchApp=Запустить Diktuj (затем подготовка – загрузка моделей)

[Messages]
cs.WelcomeLabel2=[name/ver]%n%nDiktuj přijímá nahrávky z telefonu a sám je přepíše do textu.%n%nPo instalaci se spustí průvodce Příprava, který stáhne modely (asi 5 GB). Nech počítač připojený k internetu.
ru.WelcomeLabel2=[name/ver]%n%nDiktuj принимает записи с телефона и сам расшифровывает их в текст.%n%nПосле установки запустится мастер подготовки, который скачает модели (около 5 ГБ). Не отключайте интернет.

[Tasks]
Name: "desktopicon"; Description: "{cm:DesktopIcon}"; Flags: checkedonce

[Files]
Source: "build\python\*"; DestDir: "{app}\python"; Flags: recursesubdirs createallsubdirs ignoreversion
Source: "build\ffmpeg\*"; DestDir: "{app}\ffmpeg"; Flags: ignoreversion
Source: "..\diktuj_win.py"; DestDir: "{app}\app"; Flags: ignoreversion
Source: "..\diktuj_lokal.py"; DestDir: "{app}\app"; Flags: ignoreversion
Source: "..\README_WINDOWS.md"; DestDir: "{app}"; Flags: ignoreversion
Source: "diktuj.ico"; DestDir: "{app}"; Flags: ignoreversion

[Icons]
Name: "{autoprograms}\Diktuj"; Filename: "{app}\python\pythonw.exe"; Parameters: """{app}\app\diktuj_win.py"""; WorkingDir: "{app}\app"; IconFilename: "{app}\diktuj.ico"
Name: "{autodesktop}\Diktuj"; Filename: "{app}\python\pythonw.exe"; Parameters: """{app}\app\diktuj_win.py"""; WorkingDir: "{app}\app"; IconFilename: "{app}\diktuj.ico"; Tasks: desktopicon

[Run]
Filename: "{app}\python\pythonw.exe"; Parameters: """{app}\app\diktuj_win.py"" --ui-lang={language}"; WorkingDir: "{app}\app"; Description: "{cm:LaunchApp}"; Flags: postinstall nowait skipifsilent

[UninstallRun]
Filename: "{sys}\WindowsPowerShell\v1.0\powershell.exe"; Parameters: "-NoProfile -Command ""Get-CimInstance Win32_Process | Where-Object {{ $_.CommandLine -like '*diktuj_win.py*' -or $_.CommandLine -like '*diktuj_lokal.py*' } | ForEach-Object {{ Stop-Process -Id $_.ProcessId -Force }"""; Flags: runhidden; RunOnceId: "StopDiktuj"
Filename: "{sys}\reg.exe"; Parameters: "delete HKCU\Software\Microsoft\Windows\CurrentVersion\Run /v Diktuj /f"; Flags: runhidden; RunOnceId: "RemoveAutostart"

[UninstallDelete]
Type: filesandordirs; Name: "{app}\python"
Type: filesandordirs; Name: "{app}\app"
