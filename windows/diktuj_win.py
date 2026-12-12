#!/usr/bin/env python3
"""Diktuj pro Windows 11 – přijímá nahrávky z Android aplikace Diktuj a přepisuje je přes diktuj_lokal.py.

Běží na pozadí s ikonou v oznamovací oblasti (vedle hodin):
  * telefon počítač najde sám (UDP i http://IP:port/hello) a spáruje se potvrzením kódu (bez opisování tokenu),
  * po přijetí nahrávky jedno okénko: kolik lidí mluví a jaký jazyk (Enter = přepsat, Esc = později),
  * přepisy jdou do fronty (nikdy dva najednou) a zpracuje je diktuj_lokal.py
    (Whisper + rozlišení mluvčích + úprava textu přes Ollama) → ~/Diktovani/_prepsane,
  * při prvním spuštění průvodce „Příprava“: firewall, Ollama a stažení modelů s průběhem.
Rozhraní česky nebo rusky (ui_lang = cs | ru). Protokol je stejný jako u arch/diktuj.
Log: %LOCALAPPDATA%/diktuj/diktuj.log
"""
import base64
import configparser
import datetime as dt
import hashlib
import hmac
import json
import os
import queue
import re
import secrets
import shlex
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

IS_WIN = os.name == "nt"
HOME = Path.home()
_base = os.environ.get("DIKTUJ_HOME")  # jen pro testování
if _base:
    CONFIG_DIR = DATA_DIR = Path(_base)
elif IS_WIN:
    CONFIG_DIR = Path(os.environ.get("APPDATA") or HOME / "AppData" / "Roaming") / "diktuj"
    DATA_DIR = Path(os.environ.get("LOCALAPPDATA") or HOME / "AppData" / "Local") / "diktuj"
else:
    CONFIG_DIR = HOME / ".config" / "diktuj-win"
    DATA_DIR = HOME / ".local" / "share" / "diktuj-win"
CONFIG_PATH = CONFIG_DIR / "config.ini"
SETUP_PATH = CONFIG_DIR / "setup.json"
SESSIONS_DIR = DATA_DIR / "sessions"
LOG_PATH = DATA_DIR / "diktuj.log"
OUT_DIR = HOME / "Diktovani" / "_prepsane"
APP_DIR = Path(__file__).resolve().parent
BUNDLE_DIR = APP_DIR.parent          # instalace z DiktujSetup.exe: python\, ffmpeg\, app\
FFMPEG_DIR = BUNDLE_DIR / "ffmpeg"
LOKAL = APP_DIR / "diktuj_lokal.py"

OLLAMA_API = "http://127.0.0.1:11434"
OLLAMA_MODEL = "gemma3:4b-it-qat"
OLLAMA_SETUP_URL = "https://ollama.com/download/OllamaSetup.exe"
WHISPER_MODEL = "large-v3-turbo"
WHISPER_REPO_DIR = "models--mobiuslabsgmbh--faster-whisper-large-v3-turbo"
WHISPER_BYTES = 1_620_000_000

DEFAULTS = {
    "token": "",
    "listen_port": "8765",
    "name": "",                 # jméno počítače v telefonu, prázdné = název počítače
    "speakers": "2",            # předvolba v okénku
    "language": "cs",           # předvolený jazyk nahrávek: cs | ru | mix
    "ui_lang": "cs",            # jazyk rozhraní: cs | ru
    "confirm": "dialog",        # dialog | auto (bez ptaní) | notify (jen upozornit)
    "diktuj_lokal_args": "",    # např. --names "Petr,Jana" --no-summary
}

SESSION_RE = re.compile(r"^\d{4}-\d{2}-\d{2}_\d{2}-\d{2}-\d{2}$")
AUDIO_EXTS = ("ogg", "m4a", "mp3", "wav", "opus", "flac", "aac", "3gp", "amr", "webm")
SEG_RE = re.compile(r"^seg_\d{3}\.(" + "|".join(AUDIO_EXTS) + r")$")
MAX_SEG_BYTES = 1024 * 1024 * 1024
DISCOVERY_MAGIC = b"DIKTUJ?"

GRUV = {"bg": "#282828", "bg1": "#3c3836", "bg2": "#504945", "fg": "#ebdbb2", "fg4": "#a89984",
        "gray": "#928374", "orange": "#fe8019", "green": "#b8bb26", "red": "#fb4934", "aqua": "#8ec07c",
        "yellow": "#fabd2f"}
FONT = "Segoe UI" if IS_WIN else "sans"
FONT_UI = FONT
MONO = "Consolas" if IS_WIN else "monospace"

# ------------------------------------------------------------------ texty (čeština / ruština)

UI_LANG = "cs"
TEXTS = {
    "cs": {
        "tray_title": "Diktuj – {name}",
        "tray_busy": "Přepisuje se: {name}",
        "tray_idle": "Čekám na nahrávky",
        "tray_settings": "Nastavení a párování…",
        "tray_setup": "Příprava (modely, firewall)…",
        "tray_open": "Otevřít přepisy",
        "tray_recs": "Nahrávky (název, komentář)…",
        "rec_title": "Nahrávky",
        "rec_hint": "Název a komentář jsou jen v této aplikaci na tomto počítači – do přepisu ani nikam jinam se nedostanou.",
        "rec_empty": "Žádné nezpracované nahrávky",
        "rec_name": "Název",
        "rec_note": "Komentář",
        "rec_out": "Přepis",
        "rec_open": "Otevřít přepis",
        "rec_folder": "Složka",
        "tab_pending": "Nezpracované", "tab_archive": "Archiv",
        "rec_search": "Hledat v názvu, komentáři a datu",
        "rec_nothing": "Nic nenalezeno",
        "rec_empty_arch": "Archiv je zatím prázdný – nahrávky se sem přesunou samy po přepisu",
        "rec_archive": "Archivovat", "rec_unarchive": "Vrátit z archivu",
        "rec_moved_arch": "Přesunuto do archivu ✓", "rec_moved_back": "Vráceno mezi nezpracované ✓",
        "st_done": "hotovo", "st_running": "přepisuje se", "st_queued": "ve frontě",
        "st_waiting": "čeká na potvrzení", "st_postponed": "odloženo", "st_failed": "chyba",
        "tray_pending": "Nepřepsané nahrávky…",
        "tray_quit": "Ukončit",
        "new_rec": "Nová nahrávka z telefonu",
        "files": "{n} soubor(ů), {mb:.1f} MB",
        "how_many": "Kolik lidí mluví?",
        "one_hint": "1 = bez označení mluvčích",
        "rec_lang": "Jazyk nahrávky",
        "keys_hint": "klávesy: 1–5 mluvčí · C / R / M jazyk",
        "transcribe": "Přepsat  ⏎",
        "later": "Později",
        "lang_cs": "Čeština", "lang_ru": "Ruština", "lang_mix": "CZ + RU",
        "lang_txt_cs": "čeština", "lang_txt_ru": "ruština", "lang_txt_mix": "čeština + ruština",
        "n_postponed": "Přepis odložen",
        "n_postponed_txt": "Spustíš ho v menu ikony Diktuj → Nepřepsané nahrávky",
        "n_new_notify": "Přepis spustíš v menu ikony Diktuj → Nepřepsané nahrávky",
        "n_queued": "Přepis ve frontě",
        "n_queued_txt": "{name} – začne po dokončení předchozího",
        "n_running": "Přepisuji",
        "n_running_txt": "{name}, mluvčích: {n}, {lang} – dál už vše poběží samo",
        "n_failed": "Přepis selhal",
        "n_failed_txt": "{tail} – podrobnosti v Nastavení → Log",
        "n_done": "Přepis hotový",
        "n_none": "Žádné nepřepsané nahrávky",
        "n_paired": "Telefon spárován",
        "n_setup_needed": "Dokonči přípravu (modely), jinak přepis nepoběží",
        "port_busy": "Port {port} je obsazený – neběží už Diktuj?",
        "set_title": "Diktuj – nastavení",
        "set_sub": "Příjem nahrávek z telefonu a automatický přepis",
        "set_pair_head": "Připojení telefonu",
        "set_pair_txt": "V telefonu klepni na Najít v síti → tento počítač → Spárovat.\nNa počítači pak potvrď stejný kód.",
        "set_manual": "Ručně (jen když párování nejde):",
        "token": "Token",
        "copy": "Kopírovat",
        "copied": "Zkopírováno ✓",
        "address": "Adresa",
        "set_name": "Jméno počítače v telefonu",
        "set_speakers": "Předvolba – kolik lidí obvykle mluví",
        "set_rec_lang": "Předvolba – jazyk nahrávek",
        "set_ui_lang": "Jazyk aplikace",
        "set_auto": "Přepisovat hned, bez ptaní (použije předvolbu)",
        "set_autostart": "Spouštět Diktuj po přihlášení do Windows",
        "save": "Uložit",
        "saved": "Uloženo ✓",
        "open_out": "Otevřít přepisy",
        "log": "Log",
        "set_close_hint": "Okno můžeš zavřít – Diktuj běží dál (ikona vedle hodin).",
        "pair_title": "Spárovat telefon?",
        "pair_txt": "Telefon „{name}“ se chce připojit.\nZkontroluj, že telefon ukazuje stejný kód:",
        "allow": "Povolit  ⏎",
        "deny": "Odmítnout",
        "setup_title": "Příprava Diktuj",
        "setup_sub": "Jednorázově se stáhne asi 5 GB (modely pro přepis a úpravu textu).\n"
                     "Nech počítač zapnutý a připojený k internetu – trvá to 10–30 minut.",
        "setup_public": "Síť „{net}“ je nastavená jako veřejná. Je to tvoje domácí Wi-Fi – nastavit jako soukromou (doporučeno)",
        "setup_uac": "Windows se zeptá na povolení (firewall) – potvrď Ano.",
        "step_firewall": "Povolit telefonu přístup (firewall)",
        "step_ollama": "Ollama (program pro úpravu textu)",
        "step_llm": "Model pro úpravu textu (~3 GB)",
        "step_diar": "Modely pro rozlišení mluvčích",
        "step_whisper": "Model pro přepis řeči (~1,6 GB)",
        "start_setup": "Spustit přípravu",
        "retry": "Zkusit znovu",
        "skip": "Přeskočit",
        "done_btn": "Hotovo",
        "setup_all_done": "Vše připraveno ✓ – teď spáruj telefon.",
        "downloading": "Stahuji… {done:.0f} / {total:.0f} MB",
        "installing_ollama": "Instaluji Ollamu…",
        "starting_ollama": "Spouštím Ollamu…",
        "working": "Pracuji…",
        "err_uac": "Povolení nebylo uděleno – telefon se k počítači nemusí dostat. Zkus znovu, nebo Přeskočit.",
        "err_ollama": "Ollama se nespustila. Spusť ji z nabídky Start a klikni na Zkusit znovu.",
        "err_net": "Stahování selhalo: {e}. Zkontroluj internet a klikni na Zkusit znovu.",
        "err_generic": "Chyba: {e}",
    },
    "ru": {
        "tray_title": "Diktuj – {name}",
        "tray_busy": "Расшифровывается: {name}",
        "tray_idle": "Жду записи",
        "tray_settings": "Настройки и сопряжение…",
        "tray_setup": "Подготовка (модели, брандмауэр)…",
        "tray_open": "Открыть расшифровки",
        "tray_recs": "Записи (название, комментарий)…",
        "rec_title": "Записи",
        "rec_hint": "Название и комментарий хранятся только в этом приложении на этом компьютере – в расшифровку и никуда больше они не попадают.",
        "rec_empty": "Нет необработанных записей",
        "rec_name": "Название",
        "rec_note": "Комментарий",
        "rec_out": "Расшифровка",
        "rec_open": "Открыть расшифровку",
        "rec_folder": "Папка",
        "tab_pending": "Необработанные", "tab_archive": "Архив",
        "rec_search": "Поиск по названию, комментарию и дате",
        "rec_nothing": "Ничего не найдено",
        "rec_empty_arch": "Архив пока пуст – записи попадут сюда сами после расшифровки",
        "rec_archive": "В архив", "rec_unarchive": "Вернуть из архива",
        "rec_moved_arch": "Перемещено в архив ✓", "rec_moved_back": "Возвращено в необработанные ✓",
        "st_done": "готово", "st_running": "расшифровывается", "st_queued": "в очереди",
        "st_waiting": "ждёт подтверждения", "st_postponed": "отложено", "st_failed": "ошибка",
        "tray_pending": "Нерасшифрованные записи…",
        "tray_quit": "Выход",
        "new_rec": "Новая запись с телефона",
        "files": "файлов: {n}, {mb:.1f} МБ",
        "how_many": "Сколько человек говорит?",
        "one_hint": "1 = без меток говорящих",
        "rec_lang": "Язык записи",
        "keys_hint": "клавиши: 1–5 говорящие · C / R / M язык",
        "transcribe": "Расшифровать  ⏎",
        "later": "Позже",
        "lang_cs": "Чешский", "lang_ru": "Русский", "lang_mix": "CZ + RU",
        "lang_txt_cs": "чешский", "lang_txt_ru": "русский", "lang_txt_mix": "чешский + русский",
        "n_postponed": "Расшифровка отложена",
        "n_postponed_txt": "Запустите её в меню значка Diktuj → Нерасшифрованные записи",
        "n_new_notify": "Запустите расшифровку в меню значка Diktuj → Нерасшифрованные записи",
        "n_queued": "Расшифровка в очереди",
        "n_queued_txt": "{name} – начнётся после предыдущей",
        "n_running": "Расшифровываю",
        "n_running_txt": "{name}, говорящих: {n}, {lang} – дальше всё пройдёт само",
        "n_failed": "Расшифровка не удалась",
        "n_failed_txt": "{tail} – подробности в Настройки → Журнал",
        "n_done": "Расшифровка готова",
        "n_none": "Нет нерасшифрованных записей",
        "n_paired": "Телефон подключён",
        "n_setup_needed": "Завершите подготовку (модели), иначе расшифровка не заработает",
        "port_busy": "Порт {port} занят – Diktuj уже запущен?",
        "set_title": "Diktuj – настройки",
        "set_sub": "Приём записей с телефона и автоматическая расшифровка",
        "set_pair_head": "Подключение телефона",
        "set_pair_txt": "В телефоне нажмите «Najít v síti» → этот компьютер → «Spárovat».\nЗатем подтвердите тот же код на компьютере.",
        "set_manual": "Вручную (только если сопряжение не работает):",
        "token": "Токен",
        "copy": "Копировать",
        "copied": "Скопировано ✓",
        "address": "Адрес",
        "set_name": "Имя компьютера в телефоне",
        "set_speakers": "По умолчанию – сколько человек обычно говорит",
        "set_rec_lang": "По умолчанию – язык записей",
        "set_ui_lang": "Язык приложения",
        "set_auto": "Расшифровывать сразу, без вопроса (по умолчанию)",
        "set_autostart": "Запускать Diktuj при входе в Windows",
        "save": "Сохранить",
        "saved": "Сохранено ✓",
        "open_out": "Открыть расшифровки",
        "log": "Журнал",
        "set_close_hint": "Окно можно закрыть – Diktuj продолжит работать (значок у часов).",
        "pair_title": "Подключить телефон?",
        "pair_txt": "Телефон «{name}» хочет подключиться.\nПроверьте, что телефон показывает тот же код:",
        "allow": "Разрешить  ⏎",
        "deny": "Отклонить",
        "setup_title": "Подготовка Diktuj",
        "setup_sub": "Однократно скачается около 5 ГБ (модели для расшифровки и редактирования текста).\n"
                     "Не выключайте компьютер и интернет – это займёт 10–30 минут.",
        "setup_public": "Сеть «{net}» настроена как общественная. Это ваш домашний Wi-Fi – сделать частной (рекомендуется)",
        "setup_uac": "Windows спросит разрешение (брандмауэр) – нажмите «Да».",
        "step_firewall": "Разрешить доступ телефону (брандмауэр)",
        "step_ollama": "Ollama (программа для редактирования текста)",
        "step_llm": "Модель для редактирования текста (~3 ГБ)",
        "step_diar": "Модели для различения говорящих",
        "step_whisper": "Модель распознавания речи (~1,6 ГБ)",
        "start_setup": "Начать подготовку",
        "retry": "Повторить",
        "skip": "Пропустить",
        "done_btn": "Готово",
        "setup_all_done": "Всё готово ✓ – теперь подключите телефон.",
        "downloading": "Скачиваю… {done:.0f} / {total:.0f} МБ",
        "installing_ollama": "Устанавливаю Ollama…",
        "starting_ollama": "Запускаю Ollama…",
        "working": "Работаю…",
        "err_uac": "Разрешение не получено – телефон может не подключиться. Повторите или пропустите.",
        "err_ollama": "Ollama не запустилась. Запустите её из меню «Пуск» и нажмите «Повторить».",
        "err_net": "Ошибка загрузки: {e}. Проверьте интернет и нажмите «Повторить».",
        "err_generic": "Ошибка: {e}",
    },
}


def t(key, **kw):
    s = TEXTS.get(UI_LANG, TEXTS["cs"]).get(key) or TEXTS["cs"].get(key, key)
    return s.format(**kw) if kw else s


# ------------------------------------------------------------------ pomocné


def log(msg):
    print(f"{dt.datetime.now():%Y-%m-%d %H:%M:%S} {msg}", file=sys.stderr, flush=True)


def load_config():
    cp = configparser.ConfigParser()
    cp.read_dict({"diktuj": DEFAULTS})
    if CONFIG_PATH.exists():
        cp.read(CONFIG_PATH, encoding="utf-8")
    cfg = dict(cp["diktuj"])
    if not cfg["token"]:
        cfg["token"] = secrets.token_urlsafe(12)
        save_config(cfg)
    return cfg


def save_config(cfg):
    CONFIG_DIR.mkdir(parents=True, exist_ok=True)
    cp = configparser.ConfigParser()
    cp["diktuj"] = {k: str(v) for k, v in cfg.items() if k in DEFAULTS}
    tmp = CONFIG_PATH.with_suffix(".tmp")
    with open(tmp, "w", encoding="utf-8") as f:
        cp.write(f)
    os.replace(tmp, CONFIG_PATH)


def machine_id():
    raw = ""
    if IS_WIN:
        try:
            import winreg
            with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r"SOFTWARE\Microsoft\Cryptography",
                                0, winreg.KEY_READ | winreg.KEY_WOW64_64KEY) as k:
                raw = str(winreg.QueryValueEx(k, "MachineGuid")[0])
        except OSError:
            pass
    else:
        try:
            raw = Path("/etc/machine-id").read_text().strip()
        except OSError:
            pass
    return hashlib.sha256((raw or socket.gethostname()).encode()).hexdigest()[:12]


def display_name(cfg):
    return cfg.get("name") or socket.gethostname()


def hello_info(cfg):
    return {"diktuj": 1, "name": display_name(cfg), "port": int(cfg["listen_port"]), "id": machine_id(), "pair": 1}


def local_ips():
    ips = []
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("192.168.255.255", 1))  # nic se neposílá, jen se zjistí výchozí rozhraní
        ips.append(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    try:
        for ip in socket.gethostbyname_ex(socket.gethostname())[2]:
            if ip not in ips and not ip.startswith("127.") and not ip.startswith("169.254."):
                ips.append(ip)
    except OSError:
        pass
    return [ip for ip in ips if not ip.startswith("127.")]


def seg_files(sess):
    return sorted((p for p in Path(sess).glob("seg_*") if SEG_RE.match(p.name)), key=lambda p: p.name)


def is_done(sess):
    return (Path(sess) / "done").exists()


def set_state(sess, state):
    f = Path(sess) / "state"
    tmp = f.with_name("state.tmp")
    tmp.write_text(state)
    os.replace(tmp, f)


def get_state(sess):
    sess = Path(sess)
    if is_done(sess):
        return "done"
    try:
        return (sess / "state").read_text().strip() or "received"
    except FileNotFoundError:
        if (sess / "received").exists():
            return "received"
        return "incoming" if (sess / "incoming").exists() else "unknown"


def session_summary(sess):
    segs = seg_files(sess)
    mb = sum(p.stat().st_size for p in segs) / 1024 / 1024
    return t("files", n=len(segs), mb=mb)


def open_path(p):
    p = Path(p)
    if not p.suffix:
        p.mkdir(parents=True, exist_ok=True)
    if IS_WIN:
        os.startfile(str(p))  # noqa: S606
    else:
        subprocess.Popen(["xdg-open", str(p)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def python_console_exe():
    """python.exe vedle pythonw.exe (přepis potřebuje konzolový Python, okno se ale skryje)."""
    exe = Path(sys.executable)
    if IS_WIN and exe.name.lower() == "pythonw.exe" and exe.with_name("python.exe").exists():
        return str(exe.with_name("python.exe"))
    return str(exe)


def pythonw_exe():
    exe = Path(sys.executable)
    if IS_WIN and exe.with_name("pythonw.exe").exists():
        return str(exe.with_name("pythonw.exe"))
    return str(exe)


def child_env():
    """Prostředí pro diktuj_lokal a pomocné procesy: UTF-8 a ffmpeg (přibalený nebo z wingetu) v PATH."""
    env = dict(os.environ, PYTHONUTF8="1", PYTHONIOENCODING="utf-8")
    extra = [str(FFMPEG_DIR)] if FFMPEG_DIR.is_dir() else []
    if IS_WIN:
        extra.append(str(Path(os.environ.get("LOCALAPPDATA", "")) / "Microsoft" / "WinGet" / "Links"))
        extra.append(str(Path(os.environ.get("LOCALAPPDATA", "")) / "Programs" / "Ollama"))
    env["PATH"] = os.pathsep.join(extra + [env.get("PATH", "")])
    return env


NO_WINDOW = 0x08000000 if IS_WIN else 0  # CREATE_NO_WINDOW


def run_hidden(cmd, **kw):
    return subprocess.run(cmd, stdin=subprocess.DEVNULL, creationflags=NO_WINDOW, env=child_env(), **kw)


# ------------------------------------------------------------------ autostart (Windows)

RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"


def autostart_enabled():
    if not IS_WIN:
        return False
    try:
        import winreg
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY) as k:
            winreg.QueryValueEx(k, "Diktuj")
            return True
    except OSError:
        return False


def set_autostart(on):
    if not IS_WIN:
        return
    import winreg
    with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_SET_VALUE) as k:
        if on:
            winreg.SetValueEx(k, "Diktuj", 0, winreg.REG_SZ, f'"{pythonw_exe()}" "{Path(__file__).resolve()}"')
        else:
            try:
                winreg.DeleteValue(k, "Diktuj")
            except OSError:
                pass


# ------------------------------------------------------------------ příprava (první spuštění)

SETUP_STEPS = ("firewall", "ollama", "llm", "diar", "whisper")


class StepError(Exception):
    pass


def load_setup():
    try:
        return json.loads(SETUP_PATH.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


def save_setup(done):
    CONFIG_DIR.mkdir(parents=True, exist_ok=True)
    SETUP_PATH.write_text(json.dumps(done), encoding="utf-8")


def setup_complete():
    done = load_setup()
    return all(done.get(s) for s in SETUP_STEPS)


def powershell(script, elevated=False, timeout=600):
    """Spustí PowerShell skript skrytě; elevated = přes UAC (dotaz „Chcete povolit…“). Vrací (rc, výstup)."""
    if elevated:
        enc = base64.b64encode(script.encode("utf-16-le")).decode()
        outer = (f"try {{ $p = Start-Process powershell -Verb RunAs -Wait -PassThru -WindowStyle Hidden "
                 f"-ArgumentList '-NoProfile','-EncodedCommand','{enc}' -ErrorAction Stop; exit $p.ExitCode }} "
                 f"catch {{ exit 1223 }}")
        script = outer
    enc = base64.b64encode(script.encode("utf-16-le")).decode()
    r = run_hidden(["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-EncodedCommand", enc],
                   capture_output=True, text=True, timeout=timeout)
    return r.returncode, (r.stdout or "").strip()


def public_networks():
    if not IS_WIN:
        return []
    try:
        rc, out = powershell("(Get-NetConnectionProfile | Where-Object { $_.NetworkCategory -eq 'Public' }).Name",
                             timeout=30)
        return [x for x in out.splitlines() if x.strip()] if rc == 0 else []
    except (OSError, subprocess.SubprocessError):
        return []


def firewall_rule_exists():
    if not IS_WIN:
        return True
    r = run_hidden(["netsh", "advfirewall", "firewall", "show", "rule", "name=Diktuj TCP"],
                   capture_output=True, text=True)
    return r.returncode == 0


def ollama_up():
    try:
        with urllib.request.urlopen(f"{OLLAMA_API}/api/tags", timeout=3) as r:
            return json.loads(r.read().decode("utf-8"))
    except (OSError, ValueError):
        return None


def ollama_exe():
    if IS_WIN:
        p = Path(os.environ.get("LOCALAPPDATA", "")) / "Programs" / "Ollama" / "ollama.exe"
        if p.exists():
            return p
    return None


def download(url, dest, progress):
    """Stáhne soubor s průběhem progress(podíl, text)."""
    dest = Path(dest)
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_name(dest.name + ".part")
    try:
        with urllib.request.urlopen(url, timeout=60) as r, open(tmp, "wb") as f:
            total = int(r.headers.get("Content-Length") or 0)
            got = 0
            while True:
                chunk = r.read(1 << 20)
                if not chunk:
                    break
                f.write(chunk)
                got += len(chunk)
                if total:
                    progress(got / total, t("downloading", done=got / 1e6, total=total / 1e6))
        os.replace(tmp, dest)
    except (OSError, urllib.error.URLError) as e:
        raise StepError(t("err_net", e=e)) from e


def step_firewall(cfg, progress, make_private=False):
    if not IS_WIN:
        return
    progress(None, t("setup_uac"))
    port = int(cfg["listen_port"])
    py = pythonw_exe()
    pyc = python_console_exe()
    script = "\n".join([
        'netsh advfirewall firewall delete rule name="Diktuj TCP" | Out-Null',
        'netsh advfirewall firewall delete rule name="Diktuj UDP" | Out-Null',
        'netsh advfirewall firewall delete rule name="Diktuj app" | Out-Null',
        f'netsh advfirewall firewall add rule name="Diktuj TCP" dir=in action=allow protocol=TCP localport={port} profile=private,domain | Out-Null',
        f'netsh advfirewall firewall add rule name="Diktuj UDP" dir=in action=allow protocol=UDP localport={port} profile=private,domain | Out-Null',
        f'netsh advfirewall firewall add rule name="Diktuj app" dir=in action=allow program="{py}" profile=private,domain | Out-Null',
        f'netsh advfirewall firewall add rule name="Diktuj app" dir=in action=allow program="{pyc}" profile=private,domain | Out-Null',
    ])
    if make_private:
        script += "\nGet-NetConnectionProfile | Where-Object { $_.NetworkCategory -eq 'Public' } | Set-NetConnectionProfile -NetworkCategory Private"
    rc, _ = powershell(script, elevated=True)
    if rc == 1223 or not firewall_rule_exists():
        raise StepError(t("err_uac"))


def step_ollama(cfg, progress):
    if ollama_up() is not None:
        return
    exe = ollama_exe()
    if IS_WIN and exe is None:
        setup = DATA_DIR / "OllamaSetup.exe"
        download(OLLAMA_SETUP_URL, setup, progress)
        progress(None, t("installing_ollama"))
        run_hidden([str(setup), "/VERYSILENT", "/NORESTART", "/SUPPRESSMSGBOXES"], timeout=1800)
        try:
            setup.unlink()
        except OSError:
            pass
        exe = ollama_exe()
    progress(None, t("starting_ollama"))
    if exe is not None and ollama_up() is None:
        tray = exe.with_name("ollama app.exe")
        try:
            if tray.exists():
                subprocess.Popen([str(tray)], creationflags=NO_WINDOW)
            else:
                subprocess.Popen([str(exe), "serve"], creationflags=NO_WINDOW, stdout=subprocess.DEVNULL,
                                 stderr=subprocess.DEVNULL)
        except OSError:
            pass
    for _ in range(60):
        if ollama_up() is not None:
            return
        time.sleep(2)
    raise StepError(t("err_ollama"))


def step_llm(cfg, progress):
    tags = ollama_up()
    if tags is None:
        raise StepError(t("err_ollama"))
    names = {m.get("name") for m in tags.get("models", [])} | {m.get("model") for m in tags.get("models", [])}
    if OLLAMA_MODEL in names:
        return
    req = urllib.request.Request(f"{OLLAMA_API}/api/pull", data=json.dumps({"name": OLLAMA_MODEL, "stream": True}).encode(),
                                 headers={"Content-Type": "application/json"}, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=120) as r:
            for line in r:
                try:
                    o = json.loads(line.decode("utf-8"))
                except ValueError:
                    continue
                if o.get("error"):
                    raise StepError(t("err_generic", e=o["error"]))
                total, done = o.get("total") or 0, o.get("completed") or 0
                if total:
                    progress(done / total, t("downloading", done=done / 1e6, total=total / 1e6))
                else:
                    progress(None, o.get("status", t("working")))
    except (OSError, urllib.error.URLError) as e:
        raise StepError(t("err_net", e=e)) from e


def step_diar(cfg, progress):
    progress(None, t("working"))
    r = run_hidden([python_console_exe(), str(LOKAL), "setup-diarization"], capture_output=True, text=True,
                   encoding="utf-8", errors="replace", timeout=1800)
    if r.returncode != 0:
        tail = (r.stderr or r.stdout or "").strip().splitlines()[-1:] or ["?"]
        raise StepError(t("err_net", e=tail[0]))


def hf_hub_dir():
    base = os.environ.get("HF_HUB_CACHE") or (Path(os.environ.get("HF_HOME") or HOME / ".cache" / "huggingface") / "hub")
    return Path(base)


def whisper_ready():
    d = hf_hub_dir() / WHISPER_REPO_DIR / "snapshots"
    return any(d.glob("*/model.bin")) if d.exists() else False


def dir_size(p):
    total = 0
    for root, _dirs, files in os.walk(p):
        for f in files:
            try:
                total += os.path.getsize(os.path.join(root, f))
            except OSError:
                pass
    return total


def step_whisper(cfg, progress):
    if whisper_ready():
        return
    repo = hf_hub_dir() / WHISPER_REPO_DIR
    out_log = DATA_DIR / "whisper-download.log"
    with open(out_log, "w", encoding="utf-8") as lf:  # výstup do souboru (roura by se mohla zaplnit)
        proc = subprocess.Popen(
            [python_console_exe(), "-c", f"from faster_whisper import download_model; download_model('{WHISPER_MODEL}')"],
            stdin=subprocess.DEVNULL, stdout=lf, stderr=subprocess.STDOUT, creationflags=NO_WINDOW, env=child_env())
        while proc.poll() is None:
            got = dir_size(repo) if repo.exists() else 0
            progress(min(0.99, got / WHISPER_BYTES), t("downloading", done=got / 1e6, total=WHISPER_BYTES / 1e6))
            time.sleep(1)
    if proc.returncode != 0 or not whisper_ready():
        tail = out_log.read_text(encoding="utf-8", errors="replace").strip().splitlines()[-1:] or ["?"]
        raise StepError(t("err_net", e=tail[0]))


STEP_FUNCS = {"firewall": step_firewall, "ollama": step_ollama, "llm": step_llm, "diar": step_diar,
              "whisper": step_whisper}


# ------------------------------------------------------------------ jádro aplikace


class App:
    def __init__(self):
        global UI_LANG
        self.cfg = load_config()
        for a in sys.argv[1:]:  # instalátor předá jazyk, který si uživatel vybral
            if a.startswith("--ui-lang="):
                lang = a.split("=", 1)[1].strip().lower()[:2]
                if lang in TEXTS and lang != self.cfg.get("ui_lang"):
                    self.cfg["ui_lang"] = lang
                    save_config(self.cfg)
        UI_LANG = self.cfg.get("ui_lang", "cs") if self.cfg.get("ui_lang") in TEXTS else "cs"
        self.ask_q: "queue.Queue[Path]" = queue.Queue()
        self.job_q: "queue.Queue[tuple]" = queue.Queue()
        self.ui_q: "queue.Queue" = queue.Queue()
        self.current = None
        self.tray = None
        self.root = None
        self.settings_win = None
        self.setup_win = None
        self.pair_lock = threading.Lock()

    # --- notifikace
    def notify(self, title, text):
        log(f"[upozornění] {title}: {text}")
        if self.tray is not None:
            try:
                self.tray.notify(text, title)
            except Exception:  # noqa: BLE001
                pass

    # --- práce v GUI vlákně (Tk smí jen jedno vlákno)
    def ui_call(self, fn, wait=True):
        if threading.current_thread() is threading.main_thread():
            return fn()
        done = threading.Event()
        box = {}

        def run():
            try:
                box["r"] = fn()
            except Exception as e:  # noqa: BLE001
                log(f"chyba okna: {e}")
                box["r"] = None
            done.set()

        self.ui_q.put(run)
        if wait:
            done.wait()
            return box.get("r")
        return None

    def pump_ui(self):
        try:
            while True:
                self.ui_q.get_nowait()()
        except queue.Empty:
            pass
        self.root.after(150, self.pump_ui)

    # --- vlákna
    def asker_loop(self):
        while True:
            sess = self.ask_q.get()
            try:
                self.ask(sess)
            except Exception as e:  # noqa: BLE001
                log(f"chyba při dotazu na {sess.name}: {e}")

    def ask(self, sess):
        if is_done(sess) or get_state(sess) in ("queued", "running"):
            return
        mode = self.cfg.get("confirm", "dialog").lower()
        try:
            default_n = max(1, min(5, int(self.cfg.get("speakers", "2"))))
        except ValueError:
            default_n = 2
        default_lang = self.cfg.get("language", "cs")
        if mode == "notify":
            set_state(sess, "postponed")
            self.notify(t("new_rec"), t("n_new_notify"))
            return
        if mode == "auto":
            choice = (default_n, default_lang)
        else:
            set_state(sess, "waiting")
            choice = self.ui_call(lambda: ask_dialog(self.root, t("new_rec"),
                                                     f"{sess.name}  ·  {session_summary(sess)}", default_n, default_lang))
        if choice is None:
            set_state(sess, "postponed")
            self.notify(t("n_postponed"), t("n_postponed_txt"))
            return
        n, lang = choice
        set_state(sess, "queued")
        self.job_q.put((sess, n, lang))
        if self.current is not None:
            self.notify(t("n_queued"), t("n_queued_txt", name=sess.name))

    def worker_loop(self):
        while True:
            sess, n, lang = self.job_q.get()
            self.current = sess
            self.update_tray_title()
            try:
                self.transcribe(sess, n, lang)
            except Exception as e:  # noqa: BLE001
                set_state(sess, "failed")
                log(f"přepis {sess.name} selhal: {e}")
            self.current = None
            self.update_tray_title()

    def transcribe(self, sess, n, lang="cs"):
        if is_done(sess):
            return
        if not setup_complete():
            self.notify("Diktuj", t("n_setup_needed"))
        set_state(sess, "running")
        self.notify(t("n_running"), t("n_running_txt", name=sess.name, n=n, lang=t(f"lang_txt_{lang}")))
        cmd = [python_console_exe(), str(LOKAL), "--speakers", str(n), "--language", lang,
               *shlex.split(self.cfg.get("diktuj_lokal_args", "")), "run", str(sess)]
        flags = (NO_WINDOW | 0x00004000) if IS_WIN else 0  # + BELOW_NORMAL_PRIORITY_CLASS
        log_path = sess / "diktuj-lokal.log"
        with open(log_path, "ab") as lf:
            lf.write(f"\n=== {dt.datetime.now():%Y-%m-%d %H:%M:%S} {' '.join(cmd)}\n".encode("utf-8"))
            lf.flush()
            rc = subprocess.run(cmd, stdin=subprocess.DEVNULL, stdout=lf, stderr=lf, env=child_env(),
                                creationflags=flags).returncode
        if rc != 0:
            set_state(sess, "failed")
            tail = log_path.read_text(encoding="utf-8", errors="replace").strip().splitlines()[-1:]
            self.notify(t("n_failed"), t("n_failed_txt", tail=tail[0] if tail else ""))
            return
        out = ""
        for line in reversed(log_path.read_text(encoding="utf-8", errors="replace").splitlines()):
            m = re.match(r"Hotovo: (.+?) \(trvalo", line)
            if m:
                out = m.group(1)
                break
        (sess / "done").write_text(out or "diktuj-lokal", encoding="utf-8")
        set_state(sess, "done")
        self.notify(t("n_done"), Path(out).name if out else sess.name)

    def pending(self):
        if not SESSIONS_DIR.exists():
            return []
        return [s for s in sorted(SESSIONS_DIR.iterdir())
                if s.is_dir() and (s / "received").exists() and not is_done(s)
                and get_state(s) not in ("queued", "running") and seg_files(s)]

    def resume_interrupted(self):
        if not SESSIONS_DIR.exists():
            return
        for s in sorted(SESSIONS_DIR.iterdir()):
            if not s.is_dir() or is_done(s) or not (s / "received").exists():
                continue
            st = get_state(s)
            if st in ("queued", "running"):
                try:
                    logtxt = (s / "diktuj-lokal.log").read_text(errors="replace")
                    n = int(re.findall(r"--speakers (\d)", logtxt)[-1])
                    lang = (re.findall(r"--language (\w+)", logtxt) or [self.cfg.get("language", "cs")])[-1]
                except (OSError, IndexError, ValueError):
                    n, lang = int(self.cfg.get("speakers", "2") or 2), self.cfg.get("language", "cs")
                set_state(s, "queued")
                self.job_q.put((s, n, lang))
            elif st == "waiting":
                self.ask_q.put(s)

    # --- párování telefonu (bez opisování tokenu)
    def pair_request(self, phone_name, code):
        """Ukáže okénko s kódem; vrací True, když uživatel povolí. Současně jen jedno párování."""
        if not self.pair_lock.acquire(blocking=False):
            return None
        try:
            ok = self.ui_call(lambda: pair_dialog(self.root, phone_name, code))
            if ok:
                self.notify(t("n_paired"), phone_name)
            return bool(ok)
        finally:
            self.pair_lock.release()

    def already_running(self):
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{self.cfg['listen_port']}/local/settings", timeout=2) as r:
                if r.status == 200:
                    log("Diktuj už běží – zobrazeno jeho nastavení")
                    return True
        except OSError:
            pass
        return False

    # --- síť
    def start_network(self):
        port = int(self.cfg["listen_port"])
        Receiver.app = self
        try:
            server = ThreadingHTTPServer(("0.0.0.0", port), Receiver)
        except OSError as e:
            raise RuntimeError(t("port_busy", port=port)) from e
        server.daemon_threads = True
        threading.Thread(target=server.serve_forever, daemon=True).start()
        threading.Thread(target=self.discovery_loop, daemon=True).start()
        log(f"poslouchám na portu {port}, adresy: {', '.join(local_ips()) or '?'}")

    def discovery_loop(self):
        port = int(self.cfg["listen_port"])
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind(("0.0.0.0", port))
        except OSError as e:
            log(f"hledání v síti (UDP) nejde spustit: {e}")
            return
        while True:
            try:
                data, addr = sock.recvfrom(64)
                if data.strip() == DISCOVERY_MAGIC:
                    sock.sendto(json.dumps(hello_info(self.cfg)).encode(), addr)
            except OSError:
                time.sleep(1)

    # --- ikona v oznamovací oblasti
    def start_tray(self):
        if os.environ.get("DIKTUJ_NO_TRAY"):
            return
        try:
            import pystray
            from PIL import Image, ImageDraw
        except ImportError:
            log("pystray/Pillow chybí – běžím bez ikony v oznamovací oblasti")
            return
        img = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
        d = ImageDraw.Draw(img)
        d.rounded_rectangle((2, 2, 62, 62), radius=16, fill=(40, 40, 40, 255))
        d.ellipse((20, 20, 44, 44), fill=(254, 128, 25, 255))
        item = pystray.MenuItem
        menu = pystray.Menu(
            item(lambda _: t("tray_title", name=display_name(self.cfg)), None, enabled=False),
            item(lambda _: t("tray_busy", name=self.current.name) if self.current else t("tray_idle"), None, enabled=False),
            pystray.Menu.SEPARATOR,
            item(lambda _: t("tray_settings"), lambda: self.ui_call(self.show_settings, wait=False), default=True),
            item(lambda _: t("tray_setup"), lambda: self.ui_call(self.show_setup, wait=False)),
            item(lambda _: t("tray_recs"), lambda: self.ui_call(self.show_recordings, wait=False)),
            item(lambda _: t("tray_open"), lambda: open_path(OUT_DIR)),
            item(lambda _: t("tray_pending"), lambda: self.offer_pending()),
            pystray.Menu.SEPARATOR,
            item(lambda _: t("tray_quit"), lambda: self.quit()),
        )
        self.tray = pystray.Icon("diktuj", img, "Diktuj", menu)
        self.tray.run_detached()

    def update_tray_title(self):
        if self.tray is not None:
            try:
                self.tray.title = f"Diktuj – {self.current.name}" if self.current else "Diktuj"
                self.tray.update_menu()
            except Exception:  # noqa: BLE001
                pass

    def offer_pending(self):
        items = self.pending()
        if not items:
            self.notify("Diktuj", t("n_none"))
        for s in items:
            self.ask_q.put(s)

    def quit(self):
        if self.tray is not None:
            try:
                self.tray.stop()
            except Exception:  # noqa: BLE001
                pass
        self.ui_call(self.root.destroy, wait=False)

    # --- okna
    def show_settings(self):
        if self.settings_win is not None and self.settings_win.winfo_exists():
            self.settings_win.deiconify()
            self.settings_win.lift()
            self.settings_win.focus_force()
            return
        self.settings_win = settings_window(self)

    def reopen_settings(self):
        global UI_LANG
        UI_LANG = self.cfg.get("ui_lang", "cs")
        if self.settings_win is not None and self.settings_win.winfo_exists():
            self.settings_win.destroy()
        self.settings_win = None
        self.show_settings()

    def show_recordings(self):
        if getattr(self, "rec_win", None) is not None and self.rec_win.winfo_exists():
            self.rec_win.destroy()  # otevřít znovu = načíst aktuální stav
        self.rec_win = recordings_window(self.root, t)

    def show_setup(self):
        if self.setup_win is not None and self.setup_win.winfo_exists():
            self.setup_win.deiconify()
            self.setup_win.lift()
            return
        self.setup_win = setup_window(self)

    def run(self):
        import tkinter as tk
        DATA_DIR.mkdir(parents=True, exist_ok=True)
        SESSIONS_DIR.mkdir(parents=True, exist_ok=True)
        if self.already_running():
            return 0
        self.root = tk.Tk()
        self.root.withdraw()
        self.root.title("Diktuj")
        try:
            self.start_network()
        except RuntimeError as e:
            from tkinter import messagebox
            messagebox.showerror("Diktuj", str(e))
            return 1
        threading.Thread(target=self.asker_loop, daemon=True).start()
        threading.Thread(target=self.worker_loop, daemon=True).start()
        self.start_tray()
        self.resume_interrupted()
        first_run = not (CONFIG_DIR / ".seen").exists()
        if first_run:
            (CONFIG_DIR / ".seen").touch()
            if IS_WIN:
                try:
                    set_autostart(True)
                except OSError:
                    pass
        if not setup_complete() and not os.environ.get("DIKTUJ_SKIP_SETUP"):
            self.show_setup()
        elif first_run or self.tray is None or "--settings" in sys.argv:
            self.show_settings()
        self.root.after(150, self.pump_ui)
        self.root.mainloop()
        return 0


class Receiver(BaseHTTPRequestHandler):
    app: App = None
    server_version = "diktuj"

    def log_message(self, fmt, *args):
        log("[http] " + (fmt % args))

    def _reply(self, code, body=b"ok", ctype="text/plain; charset=utf-8"):
        if isinstance(body, str):
            body = body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _auth(self):
        token = self.app.cfg.get("token", "")
        given = self.headers.get("X-Token", "")
        if token and hmac.compare_digest(given.encode(), token.encode()):
            return True
        self._reply(401, "špatný token")
        return False

    def do_GET(self):
        url = urlparse(self.path)
        if url.path == "/hello":
            return self._reply(200, json.dumps(hello_info(self.app.cfg)), "application/json")
        if url.path == "/local/settings" and self.client_address[0] == "127.0.0.1":
            self.app.ui_call(self.app.show_settings, wait=False)
            return self._reply(200)
        if url.path not in ("/ping", "/status"):
            return self._reply(404, "nenalezeno")
        if not self._auth():
            return
        if url.path == "/ping":
            return self._reply(200, "diktuj")
        names = [n for n in parse_qs(url.query).get("s", [""])[0].split(",") if SESSION_RE.match(n)][:50]
        states = {n: (get_state(SESSIONS_DIR / n) if (SESSIONS_DIR / n).is_dir() else "unknown") for n in names}
        self._reply(200, json.dumps(states), "application/json")

    def do_PUT(self):
        if not self._auth():
            return
        m = re.fullmatch(r"/upload/([^/]+)/([^/]+)", self.path)
        if not m or not SESSION_RE.match(m.group(1)) or not SEG_RE.match(m.group(2)):
            return self._reply(400, "neplatná cesta")
        session, name = m.groups()
        try:
            length = int(self.headers.get("Content-Length", "-1"))
        except ValueError:
            length = -1
        if length <= 0 or length > MAX_SEG_BYTES:
            return self._reply(400 if length <= 0 else 413, "neplatná velikost")
        sess = SESSIONS_DIR / session
        if (sess / "received").exists():
            self.rfile.read(length)
            return self._reply(200)
        sess.mkdir(parents=True, exist_ok=True)
        (sess / "incoming").touch()
        part = sess / (name + ".part")
        remaining = length
        with open(part, "wb") as f:
            while remaining > 0:
                chunk = self.rfile.read(min(65536, remaining))
                if not chunk:
                    break
                f.write(chunk)
                remaining -= len(chunk)
        if remaining:
            part.unlink(missing_ok=True)
            return self._reply(400, "neúplný přenos")
        os.replace(part, sess / name)
        self._reply(200)

    def _read_json(self, limit=1 << 20):
        length = int(self.headers.get("Content-Length", "0"))
        return json.loads(self.rfile.read(min(length, limit)).decode("utf-8"))

    def do_POST(self):
        if self.path == "/pair":
            return self._pair()
        if not self._auth():
            return
        if self.path != "/done":
            return self._reply(404, "nenalezeno")
        try:
            data = self._read_json()
            session = data["session"]
            expected = {seg["name"]: int(seg["size"]) for seg in data["segments"]}
        except (ValueError, KeyError, TypeError):
            return self._reply(400, "neplatná data")
        if not SESSION_RE.match(session) or not expected or not all(SEG_RE.match(n) for n in expected):
            return self._reply(400, "neplatná data")
        sess = SESSIONS_DIR / session
        if (sess / "received").exists():
            return self._reply(200)
        missing = [n for n, size in expected.items()
                   if not (sess / n).exists() or (sess / n).stat().st_size != size]
        if missing:
            return self._reply(409, json.dumps({"missing": missing}), "application/json")
        (sess / "received").touch()
        (sess / "incoming").unlink(missing_ok=True)
        set_state(sess, "waiting")
        self._reply(200)
        log(f"přijata nahrávka {session}")
        self.app.ask_q.put(sess)

    def _pair(self):
        """Párování: telefon pošle jméno a kód, uživatel ho na počítači potvrdí, telefon dostane token."""
        try:
            data = self._read_json(4096)
            phone = str(data.get("name", "telefon"))[:40].strip() or "telefon"
            code = str(data.get("code", ""))
        except (ValueError, TypeError):
            return self._reply(400, "neplatná data")
        if not re.fullmatch(r"\d{4,6}", code):
            return self._reply(400, "neplatný kód")
        log(f"žádost o spárování: {phone} ({self.client_address[0]})")
        ok = self.app.pair_request(phone, code)
        if ok is None:
            return self._reply(429, "už probíhá jiné párování")
        if not ok:
            return self._reply(403, "odmítnuto")
        info = hello_info(self.app.cfg)
        info["token"] = self.app.cfg["token"]
        self._reply(200, json.dumps(info), "application/json")


# ------------------------------------------------------------------ okna (gruvbox)


def _round_rect(cv, x1, y1, x2, y2, r, **kw):
    pts = [x1 + r, y1, x2 - r, y1, x2, y1, x2, y1 + r, x2, y2 - r, x2, y2, x2 - r, y2,
           x1 + r, y2, x1, y2, x1, y2 - r, x1, y1 + r, x1, y1]
    return cv.create_polygon(pts, smooth=True, **kw)


def _pill(parent, text, w, h, bg, fg, command, bold=False, size=11, canvas_bg=None):
    """Tlačítko se zaoblenými rohy (Tk je samo neumí)."""
    import tkinter as tk
    cv = tk.Canvas(parent, width=w, height=h, bg=canvas_bg or GRUV["bg"], highlightthickness=0, cursor="hand2")
    shape = _round_rect(cv, 1, 1, w - 1, h - 1, min(14, h // 2), fill=bg, outline=bg)
    label = cv.create_text(w // 2, h // 2, text=text, fill=fg, font=(FONT, size, "bold" if bold else "normal"))
    cv.bind("<Button-1>", lambda e: command())
    state = {"bg": bg, "fg": fg, "enabled": True}

    def recolor(new_bg, new_fg):
        state.update(bg=new_bg, fg=new_fg)
        cv.itemconfigure(shape, fill=new_bg, outline=new_bg)
        cv.itemconfigure(label, fill=new_fg)

    def set_text(txt):
        cv.itemconfigure(label, text=txt)

    cv.recolor = recolor
    cv.set_text = set_text
    return cv


def _chips(parent, items, selected, on_pick, w=44, h=36, sel_color=None):
    """Řada zaoblených přepínačů; items = [(hodnota, text)]."""
    import tkinter as tk
    g = GRUV
    row = tk.Frame(parent, bg=g["bg"])
    chips = {}

    def pick(v):
        for k, c in chips.items():
            c.recolor((sel_color or g["orange"]) if k == v else g["bg1"], g["bg"] if k == v else g["fg"])
        on_pick(v)

    for v, text in items:
        chips[v] = _pill(row, text, w, h, g["bg1"], g["fg"], lambda v=v: pick(v), bold=True)
        chips[v].pack(side="left", padx=2)
    pick(selected if selected in chips else items[0][0])
    row.pick = pick
    return row


class ProgressBar:
    """Zaoblený ukazatel průběhu; set(None) = neurčitý (běžící proužek)."""

    def __init__(self, parent, width=420, height=10):
        import tkinter as tk
        self.w, self.h = width, height
        self.cv = tk.Canvas(parent, width=width, height=height, bg=GRUV["bg"], highlightthickness=0)
        _round_rect(self.cv, 0, 0, width, height, height // 2, fill=GRUV["bg1"], outline=GRUV["bg1"])
        self.bar = _round_rect(self.cv, 0, 0, 1, height, height // 2, fill=GRUV["aqua"], outline=GRUV["aqua"],
                               state="hidden")
        self.frac = 0.0
        self.anim = None
        self.pos = 0

    def _draw(self, x1, x2):
        h, r = self.h, self.h // 2
        x2 = max(x2, x1 + h)
        self.cv.coords(self.bar, *[x1 + r, 0, x2 - r, 0, x2, 0, x2, r, x2, h - r, x2, h, x2 - r, h,
                                   x1 + r, h, x1, h, x1, h - r, x1, r, x1, 0])

    def set(self, frac):
        if frac is None:
            if self.anim is None:
                self._tick()
            return
        if self.anim is not None:
            self.cv.after_cancel(self.anim)
            self.anim = None
        self.frac = max(0.0, min(1.0, frac))
        self.cv.itemconfigure(self.bar, state="hidden" if self.frac <= 0 else "normal")
        self._draw(0, self.w * self.frac)

    def _tick(self):
        self.cv.itemconfigure(self.bar, state="normal")
        seg = self.w // 4
        self.pos = (self.pos + 8) % (self.w + seg)
        self._draw(max(0, self.pos - seg), min(self.w, self.pos))
        self.anim = self.cv.after(40, self._tick)


def _center(win, top_third=True):
    win.update_idletasks()
    w, h = win.winfo_reqwidth(), win.winfo_reqheight()
    y = (win.winfo_screenheight() - h) // (3 if top_third else 2)
    win.geometry(f"+{(win.winfo_screenwidth() - w) // 2}+{max(0, y)}")


def ask_dialog(root, title, info, default_speakers, default_lang="cs"):
    """Okénko: počet mluvčích (1–5), jazyk (C/R/M), Přepsat (Enter) / Později (Esc). Vrací (počet, jazyk) nebo None."""
    import tkinter as tk
    g = GRUV
    result = {"v": None}
    chosen = {"n": max(1, min(5, default_speakers)), "lang": default_lang if default_lang in ("cs", "ru", "mix") else "cs"}
    win = tk.Toplevel(root)
    win.title("Diktuj")
    win.configure(bg=g["bg"])
    win.attributes("-topmost", True)
    win.resizable(False, False)
    tk.Label(win, text=title, bg=g["bg"], fg=g["fg"], font=(FONT, 14, "bold")).pack(anchor="w", padx=24, pady=(20, 2))
    tk.Label(win, text=info, bg=g["bg"], fg=g["fg4"], font=(FONT, 10), justify="left").pack(anchor="w", padx=24)
    tk.Label(win, text=t("how_many"), bg=g["bg"], fg=g["fg"], font=(FONT, 11)).pack(anchor="w", padx=24, pady=(18, 6))
    sp = _chips(win, [(n, str(n)) for n in range(1, 6)], chosen["n"], lambda v: chosen.update(n=v))
    sp.pack(anchor="w", padx=22)
    tk.Label(win, text=t("one_hint"), bg=g["bg"], fg=g["fg4"], font=(FONT, 9)).pack(anchor="w", padx=24, pady=(4, 0))
    tk.Label(win, text=t("rec_lang"), bg=g["bg"], fg=g["fg"], font=(FONT, 11)).pack(anchor="w", padx=24, pady=(16, 6))
    lg = _chips(win, [("cs", t("lang_cs")), ("ru", t("lang_ru")), ("mix", t("lang_mix"))], chosen["lang"],
                lambda v: chosen.update(lang=v), w=104, sel_color=g["aqua"])
    lg.pack(anchor="w", padx=22)
    tk.Label(win, text=t("keys_hint"), bg=g["bg"], fg=g["fg4"], font=(FONT, 9)).pack(anchor="w", padx=24, pady=(4, 0))

    def yes():
        result["v"] = (chosen["n"], chosen["lang"])
        win.destroy()

    btns = tk.Frame(win, bg=g["bg"])
    btns.pack(fill="x", padx=22, pady=(20, 20))
    _pill(btns, t("transcribe"), 170, 40, g["green"], g["bg"], yes, bold=True).pack(side="left", padx=2)
    _pill(btns, t("later"), 110, 40, g["bg1"], g["fg"], win.destroy).pack(side="left", padx=8)
    win.bind("<Return>", lambda e: yes())
    win.bind("<KP_Enter>", lambda e: yes())
    win.bind("<Escape>", lambda e: win.destroy())
    win.protocol("WM_DELETE_WINDOW", win.destroy)
    for n in range(1, 6):
        win.bind(str(n), lambda e, n=n: sp.pick(n))
    for key, code in (("c", "cs"), ("r", "ru"), ("m", "mix")):
        win.bind(key, lambda e, code=code: lg.pick(code))
        win.bind(key.upper(), lambda e, code=code: lg.pick(code))
    _center(win)
    win.lift()
    win.focus_force()
    win.grab_set()
    root.wait_window(win)
    return result["v"]


def pair_dialog(root, phone_name, code, timeout_s=120):
    """Okénko párování: ukáže kód, který musí sedět s telefonem. Povolit (Enter) / Odmítnout (Esc)."""
    import tkinter as tk
    g = GRUV
    result = {"ok": False}
    win = tk.Toplevel(root)
    win.title("Diktuj")
    win.configure(bg=g["bg"])
    win.attributes("-topmost", True)
    win.resizable(False, False)
    tk.Label(win, text=t("pair_title"), bg=g["bg"], fg=g["fg"], font=(FONT, 14, "bold")).pack(anchor="w", padx=24, pady=(20, 4))
    tk.Label(win, text=t("pair_txt", name=phone_name), bg=g["bg"], fg=g["fg4"], font=(FONT, 10),
             justify="left").pack(anchor="w", padx=24)
    tk.Label(win, text=" ".join(code), bg=g["bg"], fg=g["orange"], font=(MONO, 32, "bold")).pack(pady=(14, 6))

    def yes():
        result["ok"] = True
        win.destroy()

    btns = tk.Frame(win, bg=g["bg"])
    btns.pack(fill="x", padx=22, pady=(12, 20))
    _pill(btns, t("allow"), 170, 40, g["green"], g["bg"], yes, bold=True).pack(side="left", padx=2)
    _pill(btns, t("deny"), 120, 40, g["bg1"], g["fg"], win.destroy).pack(side="left", padx=8)
    win.bind("<Return>", lambda e: yes())
    win.bind("<KP_Enter>", lambda e: yes())
    win.bind("<Escape>", lambda e: win.destroy())
    win.protocol("WM_DELETE_WINDOW", win.destroy)
    win.after(timeout_s * 1000, lambda: win.winfo_exists() and win.destroy())
    _center(win)
    win.lift()
    win.focus_force()
    root.wait_window(win)
    return result["ok"]


def settings_window(app):
    """Nastavení: párování, token a adresa (ručně), jméno, předvolby, jazyk aplikace, autostart."""
    import tkinter as tk
    g = GRUV
    cfg = app.cfg
    win = tk.Toplevel(app.root)
    win.title(t("set_title"))
    win.configure(bg=g["bg"])
    win.resizable(False, False)
    pad = {"padx": 24}

    def head(text, top=16):
        tk.Label(win, text=text.upper(), bg=g["bg"], fg=g["fg4"], font=(FONT, 8, "bold")).pack(anchor="w", pady=(top, 4), **pad)

    tk.Label(win, text="diktuj", bg=g["bg"], fg=g["fg"], font=(MONO, 20, "bold")).pack(anchor="w", pady=(20, 0), **pad)
    tk.Label(win, text=t("set_sub"), bg=g["bg"], fg=g["gray"], font=(FONT, 9)).pack(anchor="w", **pad)

    head(t("set_pair_head"))
    card = tk.Frame(win, bg=g["bg1"], padx=16, pady=12)
    card.pack(fill="x", **pad)
    tk.Label(card, text=t("set_pair_txt"), bg=g["bg1"], fg=g["fg"], font=(FONT, 10), justify="left").grid(
        row=0, column=0, columnspan=2, sticky="w", pady=(0, 10))
    tk.Label(card, text=t("set_manual"), bg=g["bg1"], fg=g["fg4"], font=(FONT, 9)).grid(row=1, column=0, columnspan=2, sticky="w")
    tk.Label(card, text=f"{t('token')}:", bg=g["bg1"], fg=g["fg4"], font=(FONT, 9)).grid(row=2, column=0, sticky="w", pady=(4, 0))
    tk.Label(card, text=cfg["token"], bg=g["bg1"], fg=g["orange"], font=(MONO, 14, "bold")).grid(row=3, column=0, sticky="w")

    def copy_token():
        win.clipboard_clear()
        win.clipboard_append(cfg["token"])
        copy_btn.set_text(t("copied"))
        win.after(1800, lambda: copy_btn.set_text(t("copy")))

    copy_btn = _pill(card, t("copy"), 130, 30, g["bg2"], g["fg"], copy_token, size=10, canvas_bg=g["bg1"])
    copy_btn.grid(row=3, column=1, sticky="e", padx=(16, 0))
    addrs = ", ".join(f"{ip}:{cfg['listen_port']}" for ip in local_ips()) or f"<IP>:{cfg['listen_port']}"
    tk.Label(card, text=f"{t('address')}:  {addrs}", bg=g["bg1"], fg=g["fg4"], font=(MONO, 10)).grid(
        row=4, column=0, columnspan=2, sticky="w", pady=(6, 0))

    head(t("set_name"))
    name_var = tk.StringVar(value=cfg.get("name") or socket.gethostname())
    tk.Entry(win, textvariable=name_var, bg=g["bg1"], fg=g["fg"], insertbackground=g["orange"], relief="flat",
             font=(FONT, 11), highlightthickness=1, highlightbackground=g["bg2"], highlightcolor=g["orange"]
             ).pack(fill="x", ipady=6, **pad)

    sel = {"n": int(cfg.get("speakers", "2") or 2), "lang": cfg.get("language", "cs"), "ui": cfg.get("ui_lang", "cs")}
    head(t("set_speakers"))
    _chips(win, [(n, str(n)) for n in range(1, 6)], max(1, min(5, sel["n"])), lambda v: sel.update(n=v),
           w=40, h=32).pack(anchor="w", padx=22)
    head(t("set_rec_lang"))
    _chips(win, [("cs", t("lang_cs")), ("ru", t("lang_ru")), ("mix", t("lang_mix"))], sel["lang"],
           lambda v: sel.update(lang=v), w=96, h=32, sel_color=g["aqua"]).pack(anchor="w", padx=22)
    head(t("set_ui_lang"))
    _chips(win, [("cs", "Čeština"), ("ru", "Русский")], sel["ui"], lambda v: sel.update(ui=v),
           w=96, h=32, sel_color=g["yellow"]).pack(anchor="w", padx=22)

    auto_var = tk.BooleanVar(value=cfg.get("confirm") == "auto")
    start_var = tk.BooleanVar(value=autostart_enabled())
    opts = tk.Frame(win, bg=g["bg"])
    opts.pack(anchor="w", pady=(14, 0), **pad)
    for text, var in ((t("set_auto"), auto_var), (t("set_autostart"), start_var)):
        tk.Checkbutton(opts, text=text, variable=var, bg=g["bg"], fg=g["fg"], selectcolor=g["bg1"],
                       activebackground=g["bg"], activeforeground=g["fg"], font=(FONT, 10),
                       highlightthickness=0, bd=0).pack(anchor="w", pady=2)
    if not IS_WIN:
        opts.winfo_children()[-1].configure(state="disabled")

    status = tk.Label(win, text="", bg=g["bg"], fg=g["green"], font=(FONT, 9))

    def save():
        lang_changed = sel["ui"] != cfg.get("ui_lang", "cs")
        cfg["name"] = name_var.get().strip()
        cfg["speakers"] = str(sel["n"])
        cfg["language"] = sel["lang"]
        cfg["ui_lang"] = sel["ui"]
        cfg["confirm"] = "auto" if auto_var.get() else "dialog"
        save_config(cfg)
        try:
            set_autostart(start_var.get())
        except OSError as e:
            log(f"autostart: {e}")
        if lang_changed:
            win.after(10, app.reopen_settings)
            return
        status.configure(text=t("saved"))
        win.after(1800, lambda: status.configure(text=""))

    btns = tk.Frame(win, bg=g["bg"])
    btns.pack(fill="x", pady=(20, 6), **pad)
    _pill(btns, t("save"), 120, 38, g["orange"], g["bg"], save, bold=True).pack(side="left")
    _pill(btns, t("open_out"), max(170, 9 * len(t("open_out")) + 34), 38, g["bg1"], g["fg"],
          lambda: open_path(OUT_DIR)).pack(side="left", padx=8)
    _pill(btns, t("log"), 80, 38, g["bg1"], g["fg4"], lambda: open_path(LOG_PATH) if LOG_PATH.exists() else None).pack(side="left")
    _pill(btns, t("rec_title"), max(110, 9 * len(t("rec_title")) + 34), 38, g["bg1"], g["fg"],
          app.show_recordings).pack(side="left", padx=8)
    status.pack(anchor="w", **pad)
    tk.Label(win, text=t("set_close_hint"), bg=g["bg"], fg=g["gray"], font=(FONT, 9)).pack(anchor="w", pady=(4, 18), **pad)
    win.protocol("WM_DELETE_WINDOW", win.withdraw)
    _center(win, top_third=False)
    win.lift()
    win.focus_force()
    return win


def setup_window(app):
    """Průvodce prvním spuštěním: firewall, Ollama, modely – každý krok s průběhem, opakovatelné."""
    import tkinter as tk
    g = GRUV
    win = tk.Toplevel(app.root)
    win.title(t("setup_title"))
    win.configure(bg=g["bg"])
    win.resizable(False, False)
    pad = {"padx": 24}
    tk.Label(win, text=t("setup_title"), bg=g["bg"], fg=g["fg"], font=(FONT, 16, "bold")).pack(anchor="w", pady=(20, 4), **pad)
    tk.Label(win, text=t("setup_sub"), bg=g["bg"], fg=g["fg4"], font=(FONT, 10), justify="left").pack(anchor="w", **pad)

    nets = public_networks()
    private_var = tk.BooleanVar(value=bool(nets))
    if nets:
        tk.Checkbutton(win, text=t("setup_public", net=nets[0]), variable=private_var, bg=g["bg"], fg=g["yellow"],
                       selectcolor=g["bg1"], activebackground=g["bg"], activeforeground=g["yellow"], font=(FONT, 10),
                       wraplength=440, justify="left", highlightthickness=0, bd=0).pack(anchor="w", pady=(12, 0), **pad)

    steps_box = tk.Frame(win, bg=g["bg"])
    steps_box.pack(fill="x", pady=(14, 6), **pad)
    marks, labels = {}, {}
    done = load_setup()
    for s in SETUP_STEPS:
        row = tk.Frame(steps_box, bg=g["bg"])
        row.pack(anchor="w", pady=3)
        marks[s] = tk.Label(row, text="✓" if done.get(s) else "○", width=2, bg=g["bg"],
                            fg=g["green"] if done.get(s) else g["gray"], font=(FONT, 12, "bold"))
        marks[s].pack(side="left")
        labels[s] = tk.Label(row, text=t(f"step_{s}"), bg=g["bg"], fg=g["fg"] if not done.get(s) else g["fg4"],
                             font=(FONT, 11))
        labels[s].pack(side="left")

    bar = ProgressBar(win, width=440)
    bar.cv.pack(anchor="w", pady=(10, 4), **pad)
    detail = tk.Label(win, text="", bg=g["bg"], fg=g["fg4"], font=(FONT, 9), wraplength=440, justify="left")
    detail.pack(anchor="w", **pad)
    btns = tk.Frame(win, bg=g["bg"])
    btns.pack(fill="x", pady=(16, 20), **pad)
    state = {"running": False, "failed": None}

    def ui(fn):
        app.ui_call(fn, wait=False)

    def set_mark(s, kind):
        sym, col = {"run": ("◐", g["aqua"]), "ok": ("✓", g["green"]), "err": ("✕", g["red"]),
                    "skip": ("–", g["gray"])}[kind]
        marks[s].configure(text=sym, fg=col)
        labels[s].configure(fg=g["fg4"] if kind in ("ok", "skip") else g["fg"])

    def worker(skip_failed=False):
        cur = load_setup()
        for s in SETUP_STEPS:
            if cur.get(s):
                continue
            if skip_failed and state["failed"] == s:
                ui(lambda s=s: set_mark(s, "skip"))
                continue
            ui(lambda s=s: (set_mark(s, "run"), bar.set(None), detail.configure(text=t("working"), fg=g["fg4"])))

            def progress(frac, text):
                ui(lambda: (bar.set(frac), detail.configure(text=text)))

            try:
                if s == "firewall":
                    step_firewall(app.cfg, progress, make_private=private_var.get())
                else:
                    STEP_FUNCS[s](app.cfg, progress)
            except StepError as e:
                state["failed"] = s
                ui(lambda s=s, e=e: (set_mark(s, "err"), bar.set(0), detail.configure(text=str(e), fg=g["red"]),
                                     show_buttons("error")))
                state["running"] = False
                return
            except Exception as e:  # noqa: BLE001
                log(f"příprava {s}: {e}")
                state["failed"] = s
                ui(lambda s=s, e=e: (set_mark(s, "err"), bar.set(0),
                                     detail.configure(text=t("err_generic", e=e), fg=g["red"]), show_buttons("error")))
                state["running"] = False
                return
            cur[s] = True
            save_setup(cur)
            ui(lambda s=s: (set_mark(s, "ok"), bar.set(1)))
        state["running"] = False
        ui(lambda: (detail.configure(text=t("setup_all_done"), fg=g["green"]), show_buttons("done")))

    def start(skip_failed=False):
        if state["running"]:
            return
        state["running"] = True
        show_buttons("running")
        threading.Thread(target=worker, kwargs={"skip_failed": skip_failed}, daemon=True).start()

    def finish():
        win.destroy()
        app.setup_win = None
        app.show_settings()

    def show_buttons(mode):
        for w in btns.winfo_children():
            w.destroy()
        if mode == "start":
            _pill(btns, t("start_setup"), 200, 40, g["orange"], g["bg"], start, bold=True).pack(side="left")
        elif mode == "error":
            _pill(btns, t("retry"), 160, 40, g["orange"], g["bg"], start, bold=True).pack(side="left")
            if state["failed"] in ("firewall", "llm"):  # bez těchto kroků to částečně funguje
                _pill(btns, t("skip"), 120, 40, g["bg1"], g["fg"], lambda: start(skip_failed=True)).pack(side="left", padx=8)
        elif mode == "done":
            _pill(btns, t("done_btn"), 140, 40, g["green"], g["bg"], finish, bold=True).pack(side="left")

    if setup_complete():
        detail.configure(text=t("setup_all_done"), fg=g["green"])
        show_buttons("done")
    else:
        show_buttons("start")
    win.protocol("WM_DELETE_WINDOW", lambda: (win.withdraw() if state["running"] else finish()))
    _center(win, top_third=False)
    win.lift()
    win.focus_force()
    return win


# ------------------------------------------------------------------ vlastní označení nahrávek (jen tento počítač)

LABEL_FILE = "label.json"


def read_label(sess):
    try:
        o = json.loads((Path(sess) / LABEL_FILE).read_text(encoding="utf-8"))
        return str(o.get("title", "")), str(o.get("note", ""))
    except (OSError, ValueError, AttributeError):
        return "", ""


def write_label(sess, title, note):
    """Název a komentář jen pro tuto aplikaci na tomto počítači – do přepisu ani nikam jinam nejdou."""
    f = Path(sess) / LABEL_FILE
    title, note = title.strip(), note.strip()
    if not title and not note:
        f.unlink(missing_ok=True)
        return
    tmp = f.with_name(LABEL_FILE + ".tmp")
    tmp.write_text(json.dumps({"title": title, "note": note}, ensure_ascii=False), encoding="utf-8")
    os.replace(tmp, f)


# archiv: automaticky po dokončení přepisu, ručně tlačítkem; jde vrátit zpět. Zvuk na počítači zůstává navždy.
def is_archived(sess):
    sess = Path(sess)
    return (sess / "archived").exists() or (is_done(sess) and not (sess / "keep").exists())


def set_archived(sess, on):
    sess = Path(sess)
    if on:
        (sess / "archived").touch()
        (sess / "keep").unlink(missing_ok=True)
    else:
        (sess / "archived").unlink(missing_ok=True)
        (sess / "keep").touch()


def _nice_date(name):
    try:
        d = dt.datetime.strptime(name, "%Y-%m-%d_%H-%M-%S")
        return f"{d.day}. {d.month}. {d.year}  {d:%H:%M}"
    except ValueError:
        return name


def recordings_window(root, tr, on_close=None):
    """Nahrávky: záložky Nezpracované / Archiv, hledání; vpravo název, komentář, stav, přepis, archivace."""
    import tkinter as tk
    g = GRUV
    font = FONT_UI
    win = tk.Toplevel(root) if root is not None else tk.Tk()
    win.title(tr("rec_title"))
    win.configure(bg=g["bg"])
    win.minsize(760, 500)

    state_txt = {"done": tr("st_done"), "running": tr("st_running"), "queued": tr("st_queued"),
                 "waiting": tr("st_waiting"), "postponed": tr("st_postponed"), "failed": tr("st_failed")}
    view = {"tab": "pending", "q": "", "items": []}
    cur = {"s": None}

    def all_sessions():
        if not SESSIONS_DIR.exists():
            return []
        return sorted((s for s in SESSIONS_DIR.iterdir() if s.is_dir() and (s / "received").exists()),
                      key=lambda s: s.name, reverse=True)

    def row_text(s):
        title, _ = read_label(s)
        st = state_txt.get(get_state(s), "")
        return f"  {title or _nice_date(s.name)}" + (f"   ·  {st}" if st and view["tab"] == "pending" else "")

    top = tk.Frame(win, bg=g["bg"])
    top.grid(row=0, column=0, columnspan=2, sticky="ew", padx=24, pady=(18, 2))
    tk.Label(top, text=tr("rec_title"), bg=g["bg"], fg=g["fg"], font=(font, 16, "bold")).pack(side="left")
    tabs = tk.Frame(top, bg=g["bg"])
    tabs.pack(side="left", padx=(18, 0))
    tk.Label(win, text=tr("rec_hint"), bg=g["bg"], fg=g["gray"], font=(font, 9), wraplength=700, justify="left").grid(
        row=1, column=0, columnspan=2, sticky="w", padx=24, pady=(0, 10))

    left = tk.Frame(win, bg=g["bg"])
    left.grid(row=2, column=0, sticky="nsew", padx=(24, 12), pady=(0, 20))
    q_var = tk.StringVar()
    q_entry = tk.Entry(left, textvariable=q_var, bg=g["bg1"], fg=g["fg"], insertbackground=g["orange"], relief="flat",
                       font=(font, 10), highlightthickness=1, highlightbackground=g["bg2"], highlightcolor=g["orange"])
    q_entry.pack(fill="x", ipady=4)
    tk.Label(left, text=tr("rec_search"), bg=g["bg"], fg=g["gray"], font=(font, 8)).pack(anchor="w", pady=(2, 6))
    lb = tk.Listbox(left, bg=g["bg1"], fg=g["fg"], selectbackground=g["orange"], selectforeground=g["bg"],
                    highlightthickness=0, bd=0, activestyle="none", font=(font, 11), width=34, exportselection=False)
    lb.pack(fill="both", expand=True)

    panel = tk.Frame(win, bg=g["bg"])
    panel.grid(row=2, column=1, sticky="nsew", padx=(0, 24), pady=(0, 20))
    win.grid_columnconfigure(1, weight=1)
    win.grid_rowconfigure(2, weight=1)

    info = tk.Label(panel, text="", bg=g["bg"], fg=g["fg4"], font=(font, 10), justify="left")
    info.pack(anchor="w")
    tk.Label(panel, text=tr("rec_name").upper(), bg=g["bg"], fg=g["fg4"], font=(font, 8, "bold")).pack(anchor="w", pady=(14, 4))
    title_var = tk.StringVar()
    tk.Entry(panel, textvariable=title_var, width=44, bg=g["bg1"], fg=g["fg"], insertbackground=g["orange"],
             relief="flat", font=(font, 11), highlightthickness=1, highlightbackground=g["bg2"],
             highlightcolor=g["orange"]).pack(fill="x", ipady=6)
    tk.Label(panel, text=tr("rec_note").upper(), bg=g["bg"], fg=g["fg4"], font=(font, 8, "bold")).pack(anchor="w", pady=(12, 4))
    note_t = tk.Text(panel, height=7, width=44, bg=g["bg1"], fg=g["fg"], insertbackground=g["orange"], relief="flat",
                     font=(font, 11), wrap="word", highlightthickness=1, highlightbackground=g["bg2"],
                     highlightcolor=g["orange"], padx=8, pady=6)
    note_t.pack(fill="both", expand=True)
    btns = tk.Frame(panel, bg=g["bg"])
    btns.pack(fill="x", pady=(12, 0))
    status = tk.Label(panel, text="", bg=g["bg"], fg=g["green"], font=(font, 9))
    status.pack(anchor="w", pady=(6, 0))

    def out_path(s):
        try:
            p = Path((s / "done").read_text(encoding="utf-8").strip())
            return p if p.suffix and p.exists() else None
        except OSError:
            return None

    def clear_panel():
        cur["s"] = None
        info.configure(text="")
        title_var.set("")
        note_t.delete("1.0", "end")
        for w in btns.winfo_children():
            w.destroy()

    def refresh(select=None):
        q = view["q"]
        items = [s for s in all_sessions() if is_archived(s) == (view["tab"] == "archive")]
        if q:
            def hit(s):
                title, note = read_label(s)
                return q in f"{title}\n{note}\n{_nice_date(s.name)}".lower()
            items = [s for s in items if hit(s)]
        view["items"] = items
        lb.delete(0, "end")
        for s in items:
            lb.insert("end", row_text(s))
        if not items:
            lb.insert("end", "  " + (tr("rec_nothing") if q else tr("rec_empty") if view["tab"] == "pending" else tr("rec_empty_arch")))
            clear_panel()
            return
        i = items.index(select) if select in items else 0
        lb.selection_clear(0, "end")
        lb.selection_set(i)
        show(i)

    def show(i):
        if i < 0 or i >= len(view["items"]):
            return
        s = view["items"][i]
        cur["s"] = s
        title, note = read_label(s)
        title_var.set(title)
        note_t.delete("1.0", "end")
        note_t.insert("1.0", note)
        st = state_txt.get(get_state(s), get_state(s))
        out = out_path(s)
        info.configure(text=f"{_nice_date(s.name)}\n{session_summary(s)}  ·  {st}"
                            + (f"\n{tr('rec_out')}: {out.name}" if out else ""))
        for w in btns.winfo_children():
            w.destroy()
        _pill(btns, tr("save"), 110, 36, g["orange"], g["bg"], save, bold=True).pack(side="left")
        if out:
            _pill(btns, tr("rec_open"), 150, 36, g["bg1"], g["fg"], lambda: open_path(out)).pack(side="left", padx=(8, 0))
        arch = is_archived(s)
        label = tr("rec_unarchive") if arch else tr("rec_archive")
        _pill(btns, label, max(120, 8 * len(label) + 30), 36, g["bg1"], g["fg4"],
              lambda: toggle_archive(s, not arch)).pack(side="left", padx=(8, 0))
        _pill(btns, tr("rec_folder"), 90, 36, g["bg1"], g["fg4"], lambda: open_path(s)).pack(side="left", padx=(8, 0))

    def save():
        s = cur["s"]
        if s is None:
            return
        try:
            write_label(s, title_var.get(), note_t.get("1.0", "end"))
        except OSError as e:
            status.configure(text=str(e), fg=g["red"])
            return
        refresh(select=s)
        status.configure(text=tr("saved"), fg=g["green"])
        win.after(1800, lambda: status.configure(text=""))

    def toggle_archive(s, on):
        try:
            write_label(s, title_var.get(), note_t.get("1.0", "end"))
            set_archived(s, on)
        except OSError as e:
            status.configure(text=str(e), fg=g["red"])
            return
        refresh()
        status.configure(text=tr("rec_moved_arch") if on else tr("rec_moved_back"), fg=g["green"])
        win.after(2200, lambda: status.configure(text=""))

    tab_pills = {}

    def set_tab(tab):
        view["tab"] = tab
        for k, c in tab_pills.items():
            c.recolor(g["orange"] if k == tab else g["bg1"], g["bg"] if k == tab else g["fg"])
        refresh()

    for key, text in (("pending", tr("tab_pending")), ("archive", tr("tab_archive"))):
        tab_pills[key] = _pill(tabs, text, max(110, 8 * len(text) + 30), 32, g["bg1"], g["fg"],
                               lambda key=key: set_tab(key), bold=True)
        tab_pills[key].pack(side="left", padx=2)

    def on_query(*_):
        view["q"] = q_var.get().strip().lower()
        refresh(select=cur["s"])

    q_var.trace_add("write", on_query)
    lb.bind("<<ListboxSelect>>", lambda e: lb.curselection() and show(lb.curselection()[0]))
    win.bind("<Control-s>", lambda e: save())
    set_tab("pending")

    def close():
        win.destroy()
        if on_close:
            on_close()

    win.protocol("WM_DELETE_WINDOW", close)
    win.update_idletasks()
    win.geometry(f"+{max(0, (win.winfo_screenwidth() - win.winfo_reqwidth()) // 2)}+"
                 f"{max(0, (win.winfo_screenheight() - win.winfo_reqheight()) // 3)}")
    win.lift()
    win.focus_force()
    return win


def main():
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    if sys.stderr is None or IS_WIN:  # pythonw.exe nemá konzoli → log do souboru
        try:
            if LOG_PATH.exists() and LOG_PATH.stat().st_size > 2_000_000:
                LOG_PATH.replace(LOG_PATH.with_suffix(".old.log"))
        except OSError:
            pass
        f = open(LOG_PATH, "a", encoding="utf-8", buffering=1)  # noqa: SIM115
        sys.stdout = sys.stderr = f
    if not LOKAL.exists():
        log(f"Chybí {LOKAL} – zkopíruj ho vedle diktuj_win.py")
    log("Diktuj startuje")
    return App().run()


if __name__ == "__main__":
    raise SystemExit(main())
