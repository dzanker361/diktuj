#!/usr/bin/env python3
"""diktuj-lokal v12 – lokální přepis audia (faster-whisper) + úprava textu do čitelné češtiny (Ollama).

Jazyk nahrávky: --language cs (výchozí) | ru (ruský text i shrnutí) | mix (čeština i ruština v jedné
nahrávce: jazyk se určuje u každého úseku, text zůstane v původním jazyce, shrnutí česky) | auto.

Běží na Arch Linuxu i na Windows 11 (data v %LOCALAPPDATA%/diktuj, slovník v %APPDATA%/diktuj).
Když chybí lokální model czechspeech, použije se automaticky large-v3-turbo (stáhne se sám).

Novinky v10 (rychlejší na 2jádrových strojích, kvalita prakticky stejná):
  * na procesoru se 2 jádry beam search 3 místo 5 (rozdíl v přesnosti je zanedbatelný, dekódování rychlejší)
  * pokud je v Ollama stažený gemma3:4b-it-qat, použije se místo gemma3:4b (stejný model, rychlejší na CPU)
  * shrnutí po větších částech (méně volání modelu)

Novinky v9:
  * skript si sám zjistí procesor: počet vláken = fyzická jádra (i5-7360U: 2, i5-2500: 4), AVX2
  * kontrola, že je dostupný model Whisperu (např. složka czechspeech), ještě před dotazem na mluvčí

Novinky v8:
  * spolehlivé navazování po přerušení (Ctrl+C, pád, OOM) ve všech fázích – stačí spustit stejný příkaz
    (i s --no-cache: ten jen ignoruje staré výsledky, nové se ukládají, takže další běh bez něj naváže)
  * rychlé rozlišení mluvčích (výchozí --diar-method rychly): otisk hlasu jen jednou pro každý úsek řeči
    z Whisperu + shlukování, ukládá se po souborech; původní metoda je dál k dispozici jako pyannote
  * uložené přepisy si pamatují nastavení (model, beam, VAD…), při změně se samy přepíšou
  * volitelné dávkové zpracování Whisperu (--batch 4), časy jednotlivých fází na konci
  * opakované "run" téže nahrávky nevytváří nové soubory _2, _3…

Původní v7:
Laděno pro slabší stroj (např. i5-2500, 4 jádra bez AVX2, 8 GB RAM):
  * Whisper, rozlišení mluvčích a Ollama nikdy neběží současně; model Ollama se na konci uvolní z RAM
  * kontrola Ollama a stažených modelů hned na začátku, ne až po hodinách přepisu
  * výchozí styl "citelny" (bez vycpávek, složené věty), u každého bloku krátký kontext z předchozího
  * zamítnutý výstup LLM se jednou zkusí znovu, teprve pak se nechá původní text
  * odfiltrování typických halucinací Whisperu ("Titulky vytvořil JohnyX" apod.)
  * sloučení drobných a rozdělení příliš dlouhých odstavců, závěrečné začištění mezer a velkých písmen
  * výstup: nadpis, shrnutí nahoře, pak přepis; mluvčí tučně, volitelně se jmény (--names "Petr,Jana")
  * shrnutí po částech se slučuje postupně (bez oříznutí textu)
  * --compute-type pro Whisper (na CPU bez AVX2 bývá float32 rychlejší než int8 – ověř příkazem bench)
  * příkaz bench-llm pro porovnání modelů Ollama na vzorku přepisu

Instalace (Arch Linux):
  sudo pacman -S --needed python ffmpeg ollama libnotify
  python -m venv ~/.local/share/diktuj/venv
  ~/.local/share/diktuj/venv/bin/pip install faster-whisper sherpa-onnx numpy
  sudo systemctl enable --now ollama
  ollama pull gemma3:4b
  (a spouštět přes ~/.local/share/diktuj/venv/bin/python diktuj-lokal …, nebo upravit první řádek)
"""
import argparse
import datetime as dt
import difflib
import gc
import hashlib
import inspect
import itertools
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from pathlib import Path

HOME = Path.home()
IS_WIN = os.name == "nt"
if IS_WIN:
    DATA_HOME = Path(os.environ.get("LOCALAPPDATA") or HOME / "AppData" / "Local") / "diktuj"
    CONFIG_HOME = Path(os.environ.get("APPDATA") or HOME / "AppData" / "Roaming") / "diktuj"
else:
    DATA_HOME = HOME / ".local" / "share" / "diktuj"
    CONFIG_HOME = HOME / ".config" / "diktuj"
SESSIONS_DIR = DATA_HOME / "sessions"
DEFAULT_OUT_DIR = HOME / "Diktovani" / "_prepsane"
GLOSSARY_FILE = CONFIG_HOME / "slovnik.txt"
MODELS_DIR = DATA_HOME / "models"
DIAR_DIR = MODELS_DIR / "diarization"
_SHERPA = "https://github.com/k2-fsa/sherpa-onnx/releases/download/"
DIAR_SEG_URL = _SHERPA + "speaker-segmentation-models/sherpa-onnx-pyannote-segmentation-3-0.tar.bz2"
DIAR_EMBEDDINGS = {
    "eres2net": (
        "3dspeaker_speech_eres2net_base_sv_zh-cn_3dspeaker_16k.onnx",
        _SHERPA + "speaker-recongition-models/3dspeaker_speech_eres2net_base_sv_zh-cn_3dspeaker_16k.onnx",
    ),
    "wespeaker": (
        "wespeaker_en_voxceleb_resnet34.onnx",
        _SHERPA + "speaker-recongition-models/wespeaker_en_voxceleb_resnet34.onnx",
    ),
}
DEFAULT_DIAR_EMBEDDING = "eres2net"
DIAR_METHODS = ("rychly", "pyannote")
EMB_MIN_DUR = 0.6     # kratší úseky nemají spolehlivý otisk hlasu – mluvčí se převezme od souseda
EMB_MAX_DUR = 20.0    # z dlouhých úseků stačí prvních 20 s
CLUSTER_MIN_DUR = 1.2  # pro shlukování se berou jen úseky aspoň takhle dlouhé (čistší otisky)

# --no-cache: staré výsledky se nečtou, ale nové se ukládají (další běh bez --no-cache naváže)
NO_CACHE_READ = False
PHASES: list[tuple[str, float]] = []
MAX_SPEAKERS = 8
LABEL_RE = re.compile(r"^Mluvčí (\d+):", re.MULTILINE)
DEFAULT_OLLAMA_HOST = "http://localhost:11434"
DEFAULT_OLLAMA_MODEL = "gemma3:4b"
FAST_OLLAMA_MODEL = "gemma3:4b-it-qat"  # kvantizace trénovaná Googlem: kvalita ≈ plný model, na CPU rychlejší
DEFAULT_WHISPER_MODEL = "czechspeech"
DEFAULT_COMPUTE_TYPE = "int8"
DEFAULT_STYLE = "citelny"
DEFAULT_PROMPT = "Rozhovor v češtině."
LANGUAGES = ("cs", "ru", "mix", "auto")
LANG_NAMES = {"cs": "čeština", "ru": "ruština", "mix": "čeština + ruština", "auto": "automaticky"}
LANG_PROMPTS = {
    "cs": DEFAULT_PROMPT,
    "ru": "Разговор на русском языке.",
    "mix": "Rozhovor v češtině a ruštině. Разговор на чешском и русском языках.",
    "auto": "",
}
LANG = "cs"  # nastaví main() podle --language

SESSION_RE = re.compile(r"^(\d{4}-\d{2}-\d{2})_(\d{2}-\d{2}-\d{2})$")
DATE_IN_NAME_RE = re.compile(r"(\d{4}-\d{2}-\d{2})")
AUDIO_EXTS = {".ogg", ".m4a", ".wav", ".mp3", ".flac", ".aac", ".opus", ".3gp", ".amr", ".webm"}
SEG_EXTS = (".ogg", ".m4a", ".wav", ".opus", ".mp3", ".flac", ".aac", ".3gp", ".amr", ".webm")
SENTENCE_SPLIT_RE = re.compile(r"(?<=[.!?…])\s+")
PREAMBLE_RE = re.compile(
    r"^\s*(zde je|tady je|here is|upravený|opravený|upravená|výsledek|jasně|samozřejmě|rozumím"
    r"|вот исправленный|вот отредактированный|исправленный текст|отредактированный текст|конечно)", re.IGNORECASE
)
# typické halucinace Whisperu v češtině (z titulků na internetu); segment s nimi se zahodí
HALLUCINATION_RE = re.compile(
    r"titulky\s+(?:vytvořil|vytvořila|připravil|připravila|zpracoval|zpracovala)|johny\s*x|amara\.org"
    r"|subtitles\s+by|^\s*(?:děkuji|díky)\s+za\s+(?:sledování|zhlédnutí)[.!]?\s*$"
    # ruské halucinace z titulků
    r"|субтитр|dimatorzok|редактор\s+субтитров|корректор\s+а\.|^\s*продолжение\s+следует"
    r"|^\s*спасибо\s+за\s+(?:просмотр|внимание)[.!]?\s*$",
    re.IGNORECASE,
)

EDIT_SYSTEM_PROMPT = """Jsi přesný korektor českých textů a přepisů mluveného slova.
Pravidla:
1. Oprav pouze překlepy, interpunkci, velká písmena a zjevně chybně přepsaná slova. Neměň slova ani význam, nic nepřidávej, nic nevynechávej a nic nepřekládej.
2. Zachovej všechna čísla, jména, názvy a rozdělení na odstavce (prázdný řádek mezi odstavci).
3. Řádky začínající "Mluvčí N:" ponech – štítky mluvčích nemaž, nepřidávej ani neměň.
4. Nepřidávej žádný úvodní ani závěrečný komentář – vrať pouze upravený text zadaného bloku."""

READABLE_SYSTEM_PROMPT = """Jsi redaktor přepisů mluveného slova. Převeď zadaný blok přepisu do čitelné, spisovné češtiny.
Pravidla:
1. Oprav interpunkci, velká písmena, překlepy a zjevně chybně rozpoznaná slova (podle smyslu věty).
2. Odstraň výplňová slova a opakování (prostě, vlastně, jako, no, víš, tak, jo, ehm), zbytečně opakované části vět a přeřeknutí.
3. Rozbité a nedokončené věty smysluplně slož, ale nepřidávej žádné informace, jména, čísla ani fakta, která v bloku nejsou. Nic nepřekládej.
4. Pokud je část textu nesrozumitelná a nelze ji z kontextu spolehlivě opravit, ponech ji beze změny a označ ji [?].
5. Zachovej význam, osobu mluvčího (já/my/ty) a členění na odstavce (prázdný řádek mezi odstavci).
6. Řádky začínající "Mluvčí N:" ponech na začátku řádku – štítky nemaž, nepřidávej, neslučuj ani neměň.
7. Nepřidávej žádný úvodní ani závěrečný komentář – vrať pouze upravený text zadaného bloku."""

# styl -> (prompt, výchozí min. podobnost, povolený poměr délky po úpravě)
STYLES = {
    "doslovny": (EDIT_SYSTEM_PROMPT, 0.80, (0.85, 1.15)),
    "citelny": (READABLE_SYSTEM_PROMPT, 0.50, (0.50, 1.15)),
}

EDIT_SYSTEM_PROMPT_RU = """Ты — точный корректор русских текстов и расшифровок устной речи.
Правила:
1. Исправляй только опечатки, пунктуацию, заглавные буквы и явно неверно распознанные слова. Не меняй слова и смысл, ничего не добавляй, не удаляй и не переводи.
2. Сохраняй все числа, имена, названия и разбиение на абзацы (пустая строка между абзацами).
3. Строки, начинающиеся с "Mluvčí N:", оставь как есть — метки говорящих не удаляй, не добавляй и не изменяй.
4. Не добавляй вступительных и заключительных комментариев — верни только исправленный текст фрагмента."""

READABLE_SYSTEM_PROMPT_RU = """Ты — редактор расшифровок устной речи. Преобразуй фрагмент расшифровки в читаемый литературный русский текст.
Правила:
1. Исправь пунктуацию, заглавные буквы, опечатки и явно неверно распознанные слова (по смыслу предложения).
2. Удали слова-паразиты и повторы (ну, вот, как бы, типа, это самое, короче, значит, э-э), лишние повторы частей предложений и оговорки.
3. Собери оборванные и незаконченные предложения в осмысленные, но не добавляй информации, имён, чисел или фактов, которых нет во фрагменте. Ничего не переводи.
4. Если часть текста неразборчива и её нельзя надёжно восстановить из контекста, оставь её без изменений и пометь [?].
5. Сохрани смысл, лицо говорящего (я/мы/ты) и разбиение на абзацы (пустая строка между абзацами).
6. Строки, начинающиеся с "Mluvčí N:", оставь в начале строки — метки не удаляй, не добавляй, не объединяй и не изменяй.
7. Не добавляй вступительных и заключительных комментариев — верни только отредактированный текст фрагмента."""

MIX_EDIT_RULE = ("\nDůležité: text obsahuje češtinu i ruštinu. Každou větu ponech v jazyce, ve kterém byla řečena "
                 "(ruštinu v azbuce) – nic nepřekládej a nepřepisuj do latinky. U ruských částí odstraň i ruská "
                 "výplňová slova (ну, вот, как бы, типа).")

SUMMARY_SYSTEM_PROMPT_RU = """Выпиши главные мысли из следующего русского текста (расшифровки разговора или диктовки).
Правила:
1. Используй только факты и мысли из текста, ничего не выдумывай.
2. Пиши краткие деловые пункты на русском языке; каждый начинается с "- " и стоит на отдельной строке.
3. Если в тексте есть конкретные договорённости, задачи, сроки или числа, приведи их точно.
4. Не добавляй вступительных и заключительных комментариев."""
SUMMARY_MERGE_RULE_RU = "\n5. Это частичные пункты из нескольких частей одного текста: объедини повторяющиеся пункты и оставь не более {n} самых важных."
MIX_SUMMARY_RULE = "\nDůležité: text obsahuje češtinu i ruštinu – shrnutí napiš česky."

SUMMARY_SYSTEM_PROMPT = """Vypiš nejdůležitější myšlenky z následujícího českého textu (přepisu rozhovoru nebo diktátu).
Pravidla:
1. Použij pouze fakta a myšlenky obsažené v textu, nic si nevymýšlej.
2. Vypiš stručné, věcné odrážky spisovnou češtinou; každá začíná "- " a je na samostatném řádku.
3. Pokud v textu zazní konkrétní dohody, úkoly, termíny nebo čísla, uveď je přesně.
4. Nepřidávej žádný úvodní ani závěrečný komentář."""
SUMMARY_MERGE_RULE = "\n5. Jde o dílčí body z několika částí jednoho textu: sluč opakující se body a nech nejvýše {n} nejdůležitějších."


# --------------------------------------------------------------------------- jazyk


def edit_prompt_for(style: str) -> str:
    """Systémový prompt pro úpravu textu podle stylu a jazyka nahrávky."""
    if LANG == "ru":
        return EDIT_SYSTEM_PROMPT_RU if style == "doslovny" else READABLE_SYSTEM_PROMPT_RU
    base = STYLES[style][0]
    return base + MIX_EDIT_RULE if LANG in ("mix", "auto") else base


def summary_prompts() -> tuple[str, str]:
    """(prompt shrnutí, pravidlo pro slučování s {n})."""
    if LANG == "ru":
        return SUMMARY_SYSTEM_PROMPT_RU, SUMMARY_MERGE_RULE_RU
    if LANG in ("mix", "auto"):
        return SUMMARY_SYSTEM_PROMPT + MIX_SUMMARY_RULE, SUMMARY_MERGE_RULE
    return SUMMARY_SYSTEM_PROMPT, SUMMARY_MERGE_RULE


# --------------------------------------------------------------------------- pomocné


def format_duration(seconds: float) -> str:
    sec = max(0, int(round(seconds)))
    mins, rem = divmod(sec, 60)
    hours, mins = divmod(mins, 60)
    if hours:
        return f"{hours}h {mins:02d}m {rem:02d}s"
    if mins:
        return f"{mins}m {rem:02d}s"
    return f"{rem}s"


def log(msg: str) -> None:
    print(msg, file=sys.stderr, flush=True)


class Phase:
    """Změří dobu fáze a zapíše ji do souhrnu na konci."""

    def __init__(self, name: str):
        self.name = name

    def __enter__(self):
        self.t0 = time.monotonic()
        return self

    def __exit__(self, exc_type, exc, tb):
        PHASES.append((self.name, time.monotonic() - self.t0))
        return False


def phases_summary() -> str:
    agg: dict[str, float] = {}
    for name, sec in PHASES:
        agg[name] = agg.get(name, 0.0) + sec
    return ", ".join(f"{k} {format_duration(v)}" for k, v in agg.items())


def send_notification(title: str, body: str) -> None:
    if shutil.which("notify-send"):
        subprocess.run(
            ["notify-send", "-a", "diktuj-lokal", "-t", "6000", title, body],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )


def lower_priority() -> None:
    """Nižší priorita CPU i disku, aby přepis nebrzdil práci."""
    if IS_WIN:
        try:
            import ctypes
            k32 = ctypes.windll.kernel32
            k32.SetPriorityClass(k32.GetCurrentProcess(), 0x00004000)  # BELOW_NORMAL_PRIORITY_CLASS
        except (OSError, AttributeError):
            pass
        return
    try:
        os.nice(19)
    except (OSError, AttributeError):
        pass
    if shutil.which("ionice"):
        subprocess.run(
            ["ionice", "-c3", "-p", str(os.getpid())],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )


def seg_files(sess: Path) -> list[Path]:
    files: list[Path] = []
    for ext in SEG_EXTS:
        files.extend(sess.glob(f"seg_*{ext}"))
    return sorted(files, key=lambda p: p.name)


def recording_date_str(target: Path) -> str:
    """Vrátí datum (YYYY-MM-DD) pořízení původní nahrávky, nikdy aktuální datum."""
    m = SESSION_RE.match(target.name)
    if m:
        return m.group(1)
    m_parent = SESSION_RE.match(target.parent.name)
    if m_parent:
        return m_parent.group(1)
    m_any = DATE_IN_NAME_RE.search(target.name)
    if m_any:
        return m_any.group(1)

    audio_candidate: Path | None = None
    if target.is_dir():
        segs = seg_files(target)
        if segs:
            audio_candidate = segs[0]
    elif target.suffix.lower() in AUDIO_EXTS:
        audio_candidate = target

    if audio_candidate and shutil.which("ffprobe"):
        proc = subprocess.run(
            [
                "ffprobe", "-v", "error",
                "-show_entries", "format_tags=creation_time",
                "-of", "default=noprint_wrappers=1:nokey=1",
                str(audio_candidate),
            ],
            capture_output=True,
            text=True,
        )
        raw_ct = proc.stdout.strip()
        if raw_ct:
            try:
                parsed = dt.datetime.fromisoformat(raw_ct.replace("Z", "+00:00"))
                return parsed.astimezone().strftime("%Y-%m-%d")
            except ValueError:
                m_ct = DATE_IN_NAME_RE.search(raw_ct)
                if m_ct:
                    return m_ct.group(1)

    ref_path = audio_candidate or target
    return dt.datetime.fromtimestamp(ref_path.stat().st_mtime).strftime("%Y-%m-%d")


def load_initial_prompt() -> str:
    """Slovník/kontext pro Whisper z ~/.config/diktuj/slovnik.txt (max ~600 znaků) + věta o jazyce."""
    lang_prompt = LANG_PROMPTS.get(LANG, DEFAULT_PROMPT)
    try:
        if GLOSSARY_FILE.exists():
            txt = " ".join(GLOSSARY_FILE.read_text(encoding="utf-8").split())
            if txt:
                return txt[:600] if LANG == "cs" else f"{lang_prompt} {txt}".strip()[:600]
    except OSError:
        pass
    return lang_prompt


# --------------------------------------------------------------------------- Whisper


# hrubé odhady špičky RAM při načtení (int8) v GiB; velké modely se při načítání konvertují z float16
MODEL_RAM_GIB = {"small": 1.5, "medium": 2.5, "large-v3-turbo": 2.5, "large-v3": 4.5, "large-v2": 4.5}


def available_ram_gib() -> float | None:
    try:
        import psutil  # Windows (a kdekoli, kde je nainstalovaný)
        return psutil.virtual_memory().available / 1024 ** 3
    except ImportError:
        pass
    try:
        for line in Path("/proc/meminfo").read_text().splitlines():
            if line.startswith("MemAvailable:"):
                return int(line.split()[1]) / 1024 / 1024
    except (OSError, ValueError):
        pass
    return None


def cpu_info_windows() -> dict:
    logical = os.cpu_count() or 1
    physical = 0
    try:
        import psutil
        physical = psutil.cpu_count(logical=False) or 0
    except ImportError:
        pass
    avx2 = False
    model = ""
    try:
        import ctypes
        avx2 = bool(ctypes.windll.kernel32.IsProcessorFeaturePresent(40))  # PF_AVX2_INSTRUCTIONS_AVAILABLE
    except (OSError, AttributeError):
        pass
    try:
        import winreg
        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r"HARDWARE\DESCRIPTION\System\CentralProcessor\0") as k:
            model = str(winreg.QueryValueEx(k, "ProcessorNameString")[0]).strip()
    except OSError:
        pass
    return {"model": model, "physical": physical or max(1, logical // 2), "logical": logical, "avx2": avx2}


def cpu_info() -> dict:
    """Fyzická jádra, logická vlákna a AVX2 z /proc/cpuinfo (na Windows přes psutil a WinAPI)."""
    if IS_WIN:
        return cpu_info_windows()
    logical = os.cpu_count() or 1
    cores: set[tuple[str, str]] = set()
    avx2 = False
    model = ""
    try:
        phys = core = ""
        for line in Path("/proc/cpuinfo").read_text().splitlines():
            key, _, val = line.partition(":")
            key, val = key.strip(), val.strip()
            if key == "physical id":
                phys = val
            elif key == "core id":
                core = val
            elif key == "flags" and "avx2" in val.split():
                avx2 = True
            elif key == "model name" and not model:
                model = val
            elif not line.strip() and core:
                cores.add((phys, core))
                phys = core = ""
        if core:
            cores.add((phys, core))
    except OSError:
        pass
    return {"model": model, "physical": len(cores) or logical, "logical": logical, "avx2": avx2}


def default_threads() -> int:
    """Pro Whisper i ONNX je nejrychlejší počet fyzických jader (hyperthreading tu spíš nepomáhá)."""
    return max(1, cpu_info()["physical"])


HF_WHISPER_NAMES = {
    "tiny", "tiny.en", "base", "base.en", "small", "small.en", "medium", "medium.en", "large", "large-v1",
    "large-v2", "large-v3", "large-v3-turbo", "turbo", "distil-small.en", "distil-medium.en",
    "distil-large-v2", "distil-large-v3",
}


def check_whisper_model(name: str) -> None:
    """Ověří hned na začátku, že model existuje (lokální složka, cesta, název z Hugging Face)."""
    if (MODELS_DIR / name).is_dir() or Path(name).expanduser().is_dir() or name in HF_WHISPER_NAMES or "/" in name:
        return
    raise RuntimeError(
        f"Model Whisperu '{name}' nenalezen v {MODELS_DIR}. Zkopíruj složku {MODELS_DIR / name} ze starého počítače, "
        "nebo použij standardní model, např. --whisper-model large-v3-turbo (stáhne se sám)."
    )


def resolve_model(name: str) -> str:
    """Název složky v ~/.local/share/diktuj/models (např. 'czechspeech') nebo cesta -> cesta; jinak název z Hugging Face."""
    local = MODELS_DIR / name
    if local.is_dir():
        return str(local)
    return name


def model_tag(name: str) -> str:
    """Krátký bezpečný název modelu pro názvy složek a souborů."""
    return re.sub(r"[^\w.-]+", "_", Path(name).name or name)


def check_memory(model_name: str, compute_type: str = DEFAULT_COMPUTE_TYPE) -> None:
    need = MODEL_RAM_GIB.get(model_name, 2.5 if any(k in model_name.lower() for k in ("turbo", "czechspeech")) else 3.0)
    if compute_type == "float32":
        need *= 1.6
    have = available_ram_gib()
    if have is not None and have < need and os.environ.get("DIKTUJ_FORCE") != "1":
        raise RuntimeError(
            f"Málo volné paměti pro model {model_name} ({compute_type}): volno {have:.1f} GiB, potřeba cca {need:.1f} GiB. "
            "Zavři programy (prohlížeč), nebo použij menší model. Vynutit: DIKTUJ_FORCE=1."
        )


def load_whisper(model_name: str, threads: int, compute_type: str = DEFAULT_COMPUTE_TYPE):
    check_memory(model_name, compute_type)
    try:
        from faster_whisper import WhisperModel
    except ImportError as exc:
        raise RuntimeError(
            "Chybí modul faster-whisper. Nainstaluj do venv: "
            "python -m venv ~/.local/share/diktuj/venv && ~/.local/share/diktuj/venv/bin/pip install faster-whisper"
        ) from exc
    t0 = time.monotonic()
    log(f"[Whisper] Načítám model {model_name} ({compute_type}, {threads} vláken)…")
    model = WhisperModel(resolve_model(model_name), device="cpu", compute_type=compute_type, cpu_threads=threads)
    log(f"[Whisper] Model načten za {format_duration(time.monotonic() - t0)}")
    return model


def free_model(model) -> None:
    del model
    gc.collect()


REPEAT_RE = re.compile(r"\b((?:\w+,?\s+){0,5}\w+)[,.!?]?(?:\s+\1[,.!?]?){2,}", re.IGNORECASE)


def collapse_repeats(text: str) -> str:
    """Typická halucinace Whisperu: stejná fráze 3× a víckrát za sebou -> jedna."""
    def fix(m: re.Match) -> str:
        tail = m.group(0).rstrip()[-1:]
        return m.group(1) + (tail if tail in ".!?" else "")
    return REPEAT_RE.sub(fix, text)


def clean_seg_text(text: str) -> str:
    """Text segmentu bez okrajových mezer; známé halucinace (titulky apod.) -> prázdný řetězec."""
    t = text.strip()
    if not t or HALLUCINATION_RE.search(t):
        return ""
    return t


def segments_to_text(segments, para_gap: float, on_progress=None) -> str:
    """Spojí segmenty z Whisperu do textu; nový odstavec při pauze > para_gap sekund."""
    paragraphs: list[list[str]] = []
    cur: list[str] = []
    prev_end: float | None = None
    for seg in segments:
        if on_progress:
            on_progress(seg.end)
        text = clean_seg_text(seg.text)
        if not text:
            continue
        if prev_end is not None and cur and (seg.start - prev_end) > para_gap:
            paragraphs.append(cur)
            cur = []
        cur.append(text)
        prev_end = seg.end
    if cur:
        paragraphs.append(cur)
    return collapse_repeats("\n\n".join(" ".join(p) for p in paragraphs))


def decode_audio(path: Path):
    """Dekóduje audio přes ffmpeg na mono float32 16 kHz (nezávislé na PyAV)."""
    import numpy as np

    if not shutil.which("ffmpeg"):
        raise RuntimeError("Chybí ffmpeg v PATH (sudo pacman -S ffmpeg).")
    proc = subprocess.run(
        ["ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-i", str(path),
         "-vn", "-ac", "1", "-ar", "16000", "-f", "f32le", "-"],
        capture_output=True,
    )
    if proc.returncode != 0 or not proc.stdout:
        err = proc.stderr.decode("utf-8", errors="replace")[-300:]
        raise RuntimeError(f"ffmpeg nedokázal načíst {path.name}: {err}")
    return np.frombuffer(proc.stdout, dtype=np.float32)


@dataclass
class Seg:
    start: float
    end: float
    text: str


def atomic_write(path: Path, text: str) -> None:
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(text, encoding="utf-8")
    tmp.replace(path)


def checkpoint_meta(
    src: Path, model_name: str, beam_size: int, vad: bool, vad_threshold: float, prompt: str,
    compute_type: str = DEFAULT_COMPUTE_TYPE, batch: int = 1,
) -> dict:
    st = src.stat()
    meta = {
        "src": src.name, "size": st.st_size, "mtime": int(st.st_mtime), "model": model_name,
        "beam": beam_size, "vad": vad, "thr": vad_threshold, "ct": compute_type,
        "prompt": hashlib.sha1(prompt.encode("utf-8")).hexdigest()[:12],
    }
    if batch > 1:
        meta["batch"] = batch
    if LANG != "cs":
        meta["lang"] = LANG
    return meta


def load_checkpoint(path: Path, meta: dict) -> list[Seg]:
    """Načte už přepsané úseky z rozpracovaného souboru; při jiném nastavení nebo souboru vrátí prázdný seznam."""
    if not path.exists():
        return []
    segs: list[Seg] = []
    try:
        with path.open(encoding="utf-8") as fh:
            header = json.loads(fh.readline())
            if header.get("meta") != meta:
                log("    Rozpracovaný přepis neodpovídá nastavení nebo souboru, začínám od začátku.")
                return []
            for line in fh:
                try:
                    o = json.loads(line)
                    segs.append(Seg(float(o["start"]), float(o["end"]), str(o["text"])))
                except (json.JSONDecodeError, KeyError, ValueError):
                    break  # useknutý poslední řádek po násilném ukončení
    except (OSError, json.JSONDecodeError):
        return []
    return segs


def whisper_call(model, audio, batch: int, kwargs: dict):
    """model.transcribe, nebo dávkově přes BatchedInferencePipeline; nepodporované parametry se vynechají."""
    fn = model.transcribe
    kwargs = dict(kwargs)
    if batch > 1:
        try:
            from faster_whisper import BatchedInferencePipeline
        except ImportError as exc:
            raise RuntimeError("--batch potřebuje faster-whisper 1.1 nebo novější (pip install -U faster-whisper).") from exc
        fn = BatchedInferencePipeline(model=model).transcribe
        kwargs["batch_size"] = batch
        kwargs.setdefault("vad_filter", True)  # dávkový režim dělí audio podle VAD
    params = inspect.signature(fn).parameters
    if not any(p.kind == inspect.Parameter.VAR_KEYWORD for p in params.values()):
        if "multilingual" in kwargs and "multilingual" not in params:
            log("    Pozor: tato verze faster-whisper neumí určovat jazyk po úsecích (smíšená nahrávka). "
                "Aktualizuj: pip install -U faster-whisper")
        kwargs = {k: v for k, v in kwargs.items() if k in params}
    return fn(audio, **kwargs)


def transcribe_file(
    model, src: Path, beam_size: int, para_gap: float, prompt: str,
    vad: bool = True, vad_threshold: float = 0.35,
    checkpoint: Path | None = None, meta: dict | None = None, collect: list | None = None,
    batch: int = 1,
) -> str:
    audio = decode_audio(src)
    total_dur = max(len(audio) / 16000.0, 1.0)

    done: list[Seg] = load_checkpoint(checkpoint, meta) if (checkpoint and meta) else []
    offset = done[-1].end if done else 0.0
    if done:
        log(f"    Navazuji: už přepsáno do {format_duration(offset)} z {format_duration(total_dur)}")

    fh = None
    if checkpoint and meta:
        fh = checkpoint.open("w", encoding="utf-8")
        fh.write(json.dumps({"meta": meta}, ensure_ascii=False) + "\n")
        for sg in done:
            fh.write(json.dumps({"start": sg.start, "end": sg.end, "text": sg.text}, ensure_ascii=False) + "\n")
        fh.flush()
        os.fsync(fh.fileno())

    start = time.monotonic()
    last_print = [0.0]

    def progress(end: float) -> None:
        now = time.monotonic()
        if now - last_print[0] >= 5:
            last_print[0] = now
            pct = min(99, int(end / total_dur * 100))
            log(f"    {pct}% ({format_duration(end)} / {format_duration(total_dur)}, běží {format_duration(now - start)})")

    try:
        new_iter = iter(())
        if offset < total_dur - 1.0:
            kwargs = dict(
                language={"cs": "cs", "ru": "ru"}.get(LANG),  # mix/auto: Whisper jazyk pozná sám
                beam_size=beam_size,
                condition_on_previous_text=False,
                initial_prompt=prompt or None,
            )
            if LANG == "mix":
                kwargs["multilingual"] = True  # jazyk se určuje u každého úseku (faster-whisper ≥ 1.1)
            if vad:
                kwargs["vad_filter"] = True
                kwargs["vad_parameters"] = {"threshold": vad_threshold, "min_silence_duration_ms": 500}
            segments, info = whisper_call(model, audio[int(offset * 16000):], batch, kwargs)
            after_vad = getattr(info, "duration_after_vad", None)
            if vad and after_vad is not None:
                log(f"    VAD (práh {vad_threshold}): řeč nalezena v {format_duration(after_vad)} z {format_duration(total_dur - offset)}")

            def shifted():
                for sg in segments:
                    seg = Seg(sg.start + offset, sg.end + offset, sg.text)
                    if fh is not None and seg.text.strip():
                        fh.write(json.dumps({"start": seg.start, "end": seg.end, "text": seg.text}, ensure_ascii=False) + "\n")
                        fh.flush()
                        os.fsync(fh.fileno())
                    yield seg

            new_iter = shifted()

        def tee():
            for sg in itertools.chain(done, new_iter):
                if collect is not None:
                    collect.append(sg)
                yield sg

        return segments_to_text(tee(), para_gap, progress)
    finally:
        if fh is not None:
            fh.close()


# --------------------------------------------------------------------------- mluvčí (diarizace)


def save_segments_json(path: Path, segs: list[Seg], meta: dict | None = None) -> None:
    data = {"meta": meta, "segments": [{"start": s.start, "end": s.end, "text": s.text} for s in segs]}
    atomic_write(path, json.dumps(data, ensure_ascii=False))


def load_segments_json(path: Path) -> tuple[dict | None, list[Seg]] | None:
    """Vrací (nastavení, úseky); starý formát (jen seznam) má nastavení None."""
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        meta = None
        if isinstance(data, dict):
            meta, data = data.get("meta"), data["segments"]
        return meta, [Seg(float(o["start"]), float(o["end"]), str(o["text"])) for o in data]
    except (OSError, ValueError, KeyError, TypeError):
        return None


def diar_model_paths(embedding: str) -> tuple[Path, Path]:
    seg_dir = DIAR_DIR / "sherpa-onnx-pyannote-segmentation-3-0"
    seg_model = seg_dir / "model.int8.onnx"
    if not seg_model.exists():
        seg_model = seg_dir / "model.onnx"
    return seg_model, DIAR_DIR / DIAR_EMBEDDINGS[embedding][0]


def check_diarization_ready(embedding: str, method: str = "rychly") -> None:
    """Zkontroluje balíček i modely hned na začátku, aby chyba nepřišla až po hodinách přepisu."""
    try:
        import sherpa_onnx  # noqa: F401
    except ImportError as exc:
        raise RuntimeError(
            f"Pro rozlišení mluvčích chybí balíček sherpa-onnx. Nainstaluj: {sys.executable} -m pip install sherpa-onnx "
            "a pak spusť: diktuj-lokal setup-diarization (nebo použij --speakers 1)."
        ) from exc
    seg_model, emb_model = diar_model_paths(embedding)
    if not emb_model.exists() or (method == "pyannote" and not seg_model.exists()):
        raise RuntimeError("Chybí modely pro rozlišení mluvčích. Spusť: diktuj-lokal setup-diarization (nebo použij --speakers 1).")


def _download(url: str, dest: Path, label: str) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_name(dest.name + ".part")
    last = [-10]

    def hook(blocks, bsize, total):
        if total > 0:
            pct = min(100, int(blocks * bsize * 100 / total))
            if pct >= last[0] + 10:
                last[0] = pct
                log(f"  {label}: {pct}%")

    urllib.request.urlretrieve(url, tmp, hook)
    tmp.replace(dest)


def cmd_setup_diarization(args) -> int:
    try:
        import sherpa_onnx  # noqa: F401
    except ImportError as exc:
        raise RuntimeError(f"Nejdřív nainstaluj balíček: {sys.executable} -m pip install sherpa-onnx") from exc
    seg_model, _ = diar_model_paths(DEFAULT_DIAR_EMBEDDING)
    if not seg_model.exists():
        log("Stahuji segmentační model (7 MB)…")
        tar_path = DIAR_DIR / "segmentation.tar.bz2"
        _download(DIAR_SEG_URL, tar_path, "segmentace")
        with tarfile.open(tar_path, "r:bz2") as tf:
            try:
                tf.extractall(DIAR_DIR, filter="data")
            except TypeError:  # starší Python bez parametru filter
                tf.extractall(DIAR_DIR)
        tar_path.unlink(missing_ok=True)
    for key, (fname, url) in DIAR_EMBEDDINGS.items():
        target = DIAR_DIR / fname
        if target.exists():
            continue
        log(f"Stahuji model hlasů {key}…")
        _download(url, target, key)
    log(f"Hotovo, modely jsou v {DIAR_DIR}")
    return 0


def diarize_audio(audio, num_speakers: int, embedding: str, threads: int) -> list[tuple[float, float, int]]:
    import numpy as np
    import sherpa_onnx

    seg_model, emb_model = diar_model_paths(embedding)
    cfg = sherpa_onnx.OfflineSpeakerDiarizationConfig(
        segmentation=sherpa_onnx.OfflineSpeakerSegmentationModelConfig(
            pyannote=sherpa_onnx.OfflineSpeakerSegmentationPyannoteModelConfig(model=str(seg_model)),
            num_threads=threads,
        ),
        embedding=sherpa_onnx.SpeakerEmbeddingExtractorConfig(model=str(emb_model), num_threads=threads),
        clustering=sherpa_onnx.FastClusteringConfig(num_clusters=num_speakers, threshold=0.5),
        min_duration_on=0.3,
        min_duration_off=0.5,
    )
    if not cfg.validate():
        raise RuntimeError("Konfigurace rozlišení mluvčích není platná (zkontroluj modely).")
    sd = sherpa_onnx.OfflineSpeakerDiarization(cfg)
    audio = np.nan_to_num(np.asarray(audio, dtype=np.float32))
    last = [0]

    def progress(done: int, total: int) -> int:
        pct = int(done * 100 / max(total, 1))
        if pct >= last[0] + 10:
            last[0] = pct
            log(f"[Mluvčí] {pct}%")
        return 0

    result = sd.process(audio, callback=progress).sort_by_start_time()
    return [(float(r.start), float(r.end), int(r.speaker)) for r in result]


def diarize_session(
    files: list[Path], num_speakers: int, embedding: str, threads: int, cache_file: Path
) -> tuple[list[tuple[float, float, int]], list[float]]:
    """Rozliší mluvčí v celé session najednou (kvůli shodným číslům mluvčích napříč soubory)."""
    import numpy as np

    sig = {
        "files": [[f.name, f.stat().st_size, int(f.stat().st_mtime)] for f in files],
        "n": num_speakers,
        "emb": embedding,
    }
    if cache_file.exists() and not NO_CACHE_READ:
        try:
            c = json.loads(cache_file.read_text(encoding="utf-8"))
            if c.get("sig") == sig:
                log("[Mluvčí] použita uložená diarizace")
                return [(float(a), float(b), int(k)) for a, b, k in c["turns"]], [float(x) for x in c["offsets"]]
        except (OSError, ValueError, KeyError, TypeError):
            pass

    log(f"[Mluvčí] Rozlišuji {num_speakers} mluvčí metodou pyannote (celá session najednou, "
        "bez průběžného ukládání – může trvat zhruba polovinu délky nahrávky)…")
    t0 = time.monotonic()
    chunks, offsets, pos = [], [], 0.0
    for f in files:
        a = decode_audio(f)
        offsets.append(pos)
        pos += len(a) / 16000.0
        chunks.append(a)
    audio = np.concatenate(chunks)
    del chunks
    turns = diarize_audio(audio, num_speakers, embedding, threads)
    del audio
    gc.collect()
    atomic_write(cache_file, json.dumps({"sig": sig, "turns": turns, "offsets": offsets}))
    log(f"[Mluvčí] Hotovo za {format_duration(time.monotonic() - t0)}")
    return turns, offsets


def assign_speakers(segs: list[Seg], turns: list[tuple[float, float, int]]) -> list[int]:
    """Každému segmentu z Whisperu přiřadí mluvčího s největším překryvem; čísla podle prvního výskytu."""
    turns = sorted(turns)
    raw: list[int] = []
    prev: int | None = None
    for sg in segs:
        ov: dict[int, float] = {}
        for s, e, k in turns:
            if s >= sg.end:
                break
            o = min(e, sg.end) - max(s, sg.start)
            if o > 0:
                ov[k] = ov.get(k, 0.0) + o
        if ov:
            spk = max(ov, key=ov.get)
        else:
            best = None
            for s, e, k in turns:
                dist = max(0.0, s - sg.end, sg.start - e)
                if best is None or dist < best[0]:
                    best = (dist, k)
            if best is not None and best[0] <= 1.5:
                spk = best[1]
            else:
                spk = prev if prev is not None else (turns[0][2] if turns else 0)
        raw.append(spk)
        prev = spk
    return renumber(raw)


def renumber(raw: list[int]) -> list[int]:
    """Čísla mluvčích podle prvního výskytu (kdo promluví první, je Mluvčí 1)."""
    order: dict[int, int] = {}
    for k in raw:
        order.setdefault(k, len(order))
    return [order[k] for k in raw]


def speaker_text(segs: list[Seg], labels: list[int], para_gap: float) -> str:
    """Odstavec končí při změně mluvčího nebo pauze; štítek 'Mluvčí N:' je na začátku každé repliky."""
    paragraphs: list[tuple[int, bool, list[str]]] = []
    cur: list[str] = []
    cur_spk: int | None = None
    last_para_spk: int | None = None
    labeled = True
    prev_end: float | None = None
    for sg, spk in zip(segs, labels):
        text = clean_seg_text(sg.text)
        if not text:
            continue
        gap = prev_end is not None and (sg.start - prev_end) > para_gap
        if cur and (spk != cur_spk or gap):
            paragraphs.append((cur_spk, labeled, cur))
            last_para_spk = cur_spk
            cur = []
        if not cur:
            labeled = spk != last_para_spk
            cur_spk = spk
        cur.append(text)
        prev_end = sg.end
    if cur:
        paragraphs.append((cur_spk, labeled, cur))
    out = []
    for spk, lab, texts in paragraphs:
        body = " ".join(texts)
        out.append(f"Mluvčí {spk + 1}: {body}" if lab else body)
    return collapse_repeats("\n\n".join(out))


def load_extractor(embedding: str, threads: int):
    import sherpa_onnx

    _, emb_model = diar_model_paths(embedding)
    cfg = sherpa_onnx.SpeakerEmbeddingExtractorConfig(model=str(emb_model), num_threads=threads)
    if hasattr(cfg, "validate") and not cfg.validate():
        raise RuntimeError("Konfigurace modelu hlasů není platná (zkontroluj modely).")
    return sherpa_onnx.SpeakerEmbeddingExtractor(cfg)


def file_embeddings(idx: int, src: Path, segs: list[Seg], embedding: str, threads: int,
                    work_dir: Path, state: dict) -> list[list[float] | None]:
    """Otisk hlasu pro každý úsek jednoho souboru; uloží se, takže po přerušení se soubor nepočítá znovu."""
    import numpy as np

    st = src.stat()
    sig = {
        "src": src.name, "size": st.st_size, "mtime": int(st.st_mtime), "emb": embedding, "v": 1,
        "segs": hashlib.sha1(json.dumps([[round(s.start, 2), round(s.end, 2)] for s in segs]).encode()).hexdigest()[:16],
    }
    cache = work_dir / f"{idx:03d}_{src.stem}.hlasy_{embedding}.json"
    if cache.exists() and not NO_CACHE_READ:
        try:
            c = json.loads(cache.read_text(encoding="utf-8"))
            if c.get("sig") == sig and len(c["emb"]) == len(segs):
                return c["emb"]
        except (OSError, ValueError, KeyError, TypeError):
            pass

    if state.get("extractor") is None:
        state["extractor"] = load_extractor(embedding, threads)
    ex = state["extractor"]
    audio = decode_audio(src)
    out: list[list[float] | None] = []
    for sg in segs:
        if sg.end - sg.start < EMB_MIN_DUR or not clean_seg_text(sg.text):
            out.append(None)
            continue
        a = audio[int(sg.start * 16000):int(min(sg.end, sg.start + EMB_MAX_DUR) * 16000)]
        if len(a) < int(EMB_MIN_DUR * 16000):
            out.append(None)
            continue
        stream = ex.create_stream()
        stream.accept_waveform(sample_rate=16000, waveform=np.ascontiguousarray(a, dtype=np.float32))
        stream.input_finished()
        if not ex.is_ready(stream):
            out.append(None)
            continue
        v = np.asarray(ex.compute(stream), dtype=np.float32)
        nrm = float(np.linalg.norm(v))
        out.append([round(float(x), 5) for x in v / nrm] if nrm > 0 else None)
    del audio
    atomic_write(cache, json.dumps({"sig": sig, "emb": out}))
    return out


def agglomerate(X, k: int):
    """Shlukování s průměrnou vazbou (kosinová podobnost) až na k shluků; vrací štítky."""
    import numpy as np

    m = len(X)
    S = (X @ X.T).astype(np.float32)
    np.fill_diagonal(S, -np.inf)
    sizes = np.ones(m, dtype=np.float32)
    labels = np.arange(m)
    for _ in range(m - k):
        i, j = divmod(int(np.argmax(S)), m)
        if not np.isfinite(S[i, j]):
            break
        if j < i:
            i, j = j, i
        row = (sizes[i] * S[i] + sizes[j] * S[j]) / (sizes[i] + sizes[j])
        S[i, :] = row
        S[:, i] = row
        S[i, i] = -np.inf
        S[j, :] = -np.inf
        S[:, j] = -np.inf
        sizes[i] += sizes[j]
        labels[labels == j] = i
    return labels


def cluster_speakers(X, dur, n: int):
    """Rozdělí otisky hlasů do n mluvčích.

    1) průměrná vazba na delších úsecích do n+6 shluků, 2) z nich n co nejodlišnějších (s rozumným podílem
    řeči – drobné odlehlé shluky nevyhrají), 3) zpřesnění k-means na kouli. Vrací štítek pro každý řádek X.
    """
    import numpy as np

    m = len(X)
    if m <= n:
        return np.arange(m)
    base = np.where(dur >= CLUSTER_MIN_DUR)[0]
    if len(base) < 3 * n:
        base = np.arange(m)
    base = base[np.argsort(-dur[base])][:2000]
    Xb, db = X[base], dur[base]
    lab = agglomerate(Xb, min(len(base), n + 6))
    total = float(db.sum()) or 1.0
    cands = []
    for g in np.unique(lab):
        mem = lab == g
        c = (Xb[mem] * db[mem, None]).sum(axis=0)
        cands.append((float(db[mem].sum()) / total, c / (np.linalg.norm(c) or 1.0)))
    cands.sort(key=lambda t: -t[0])
    pool = [c for c in cands if c[0] >= 0.02]
    if len(pool) < n:
        pool = cands
    chosen = [pool.pop(0)[1]]
    while len(chosen) < n and pool:
        sims = [max(float(c @ ch) for ch in chosen) for _, c in pool]
        chosen.append(pool.pop(int(np.argmin(sims)))[1])
    C = np.stack(chosen)
    for _ in range(20):
        lab_all = np.argmax(Xb @ C.T, axis=1)
        newC = C.copy()
        for k in range(len(C)):
            mem = lab_all == k
            if mem.any():
                c = (Xb[mem] * db[mem, None]).sum(axis=0)
                newC[k] = c / (np.linalg.norm(c) or 1.0)
        if np.allclose(newC, C, atol=1e-5):
            break
        C = newC
    return np.argmax(X @ C.T, axis=1)


def fast_speaker_labels(items: list[Seg], per_file: list[tuple[Path, list[Seg]]], work_dir: Path,
                        num_speakers: int, args) -> list[int]:
    import numpy as np

    log(f"[Mluvčí] Rozlišuji {num_speakers} mluvčí (rychlá metoda, ukládá se po souborech)…")
    state: dict = {}
    embs: list[list[float] | None] = []
    try:
        for idx, (src, segs) in enumerate(per_file, start=1):
            t0 = time.monotonic()
            embs.extend(file_embeddings(idx, src, segs, args.diar_embedding, args.threads, work_dir, state))
            log(f"[Mluvčí {idx}/{len(per_file)}] {src.name} hotovo za {format_duration(time.monotonic() - t0)}")
    finally:
        state.clear()
        gc.collect()
    have = [i for i, e in enumerate(embs) if e is not None]
    if not have:
        log("[Mluvčí] Žádný úsek není dost dlouhý pro rozpoznání hlasu – vše jako Mluvčí 1.")
        return [0] * len(items)
    X = np.asarray([embs[i] for i in have], dtype=np.float32)
    dur = np.asarray([min(items[i].end - items[i].start, EMB_MAX_DUR) for i in have], dtype=np.float32)
    lab = cluster_speakers(X, dur, num_speakers)
    raw: list[int | None] = [None] * len(items)
    for i, k in zip(have, lab):
        raw[i] = int(k)
    # krátké úseky bez otisku: mluvčí z nejbližšího (časově) úseku s otiskem
    for i in range(len(raw)):
        if raw[i] is None:
            best = None
            for j in (i - 1, i + 1):
                if 0 <= j < len(raw) and raw[j] is not None:
                    gap = abs(items[j].start - items[i].end) if j > i else abs(items[i].start - items[j].end)
                    if best is None or gap < best[0]:
                        best = (gap, raw[j])
            if best is None:
                prev = next((raw[j] for j in range(i - 1, -1, -1) if raw[j] is not None), None)
                nxt = next((raw[j] for j in range(i + 1, len(raw)) if raw[j] is not None), 0)
                best = (0, prev if prev is not None else nxt)
            raw[i] = best[1]
    return renumber([int(k) for k in raw])


def label_speakers(per_file: list[tuple[Path, list[Seg]]], work_dir: Path, num_speakers: int, args) -> str:
    files = [src for src, _ in per_file]
    if args.diar_method == "pyannote":
        cache_file = work_dir / f"diarizace_{num_speakers}_{args.diar_embedding}.json"
        turns, offsets = diarize_session(files, num_speakers, args.diar_embedding, args.threads, cache_file)
    else:
        offsets, pos = [], 0.0
        for src, segs in per_file:  # časy jen pro pořadí; rychlá metoda pracuje po souborech
            offsets.append(pos)
            pos += (segs[-1].end if segs else 0.0) + 1.0
    items: list[Seg] = []
    for (src, segs), off in zip(per_file, offsets):
        items.extend(Seg(sg.start + off, sg.end + off, sg.text) for sg in segs)
    if args.diar_method == "pyannote":
        labels = assign_speakers(items, turns)
    else:
        labels = fast_speaker_labels(items, per_file, work_dir, num_speakers, args)
    found = len(set(labels))
    if found < num_speakers:
        log(f"[Mluvčí] Pozor: nalezeno jen {found} z {num_speakers} mluvčích v textu.")
    return speaker_text(items, labels, args.para_gap) + "\n"


def run_whisper_local(
    audio_inputs: list[Path],
    work_dir: Path,
    model_name: str,
    threads: int,
    beam_size: int,
    para_gap: float,
    use_cache: bool,
    vad: bool = True,
    vad_threshold: float = 0.35,
    need_segments: bool = False,
    compute_type: str = DEFAULT_COMPUTE_TYPE,
    batch: int = 1,
) -> tuple[str, list[tuple[Path, list[Seg]]]]:
    work_dir.mkdir(parents=True, exist_ok=True)
    total = len(audio_inputs)
    prompt = load_initial_prompt()
    model = None
    parts: list[str] = []
    per_file: list[tuple[Path, list[Seg]]] = []

    try:
        for idx, src in enumerate(audio_inputs, start=1):
            cache_file = work_dir / f"{idx:03d}_{src.stem}.txt"
            seg_json = work_dir / f"{idx:03d}_{src.stem}.segments.json"
            partial = work_dir / f"{idx:03d}_{src.stem}.partial.jsonl"
            meta = checkpoint_meta(src, model_name, beam_size, vad, vad_threshold, prompt, compute_type, batch)
            txt_fresh = cache_file.exists() and cache_file.stat().st_mtime >= src.stat().st_mtime
            loaded = load_segments_json(seg_json) if use_cache else None
            segs: list[Seg] = []
            text: str | None = None
            if loaded is not None:
                saved_meta, saved_segs = loaded
                # starý formát bez nastavení platí, pokud je přepis novější než nahrávka
                if (saved_meta is None and txt_fresh) or saved_meta == meta:
                    segs = saved_segs
                    text = segments_to_text(segs, para_gap).strip()  # znovu složit (nové filtry, --para-gap)
                elif saved_meta is not None:
                    log(f"[Přepis {idx}/{total}] {src.name}: uložený přepis má jiné nastavení, přepisuji znovu")
            elif use_cache and txt_fresh and not need_segments:
                text = cache_file.read_text(encoding="utf-8").strip()
            if text is not None:
                log(f"[Přepis {idx}/{total}] {src.name}: použit uložený přepis")
            else:
                if not use_cache:
                    partial.unlink(missing_ok=True)
                if model is None:
                    model = load_whisper(model_name, threads, compute_type)
                pct = int((idx - 1) / max(total, 1) * 100)
                log(f"[Přepis {idx}/{total} | {pct}%] Zpracovávám: {src.name}")
                t0 = time.monotonic()
                collected: list[Seg] = []
                text = transcribe_file(
                    model, src, beam_size, para_gap, prompt, vad, vad_threshold,
                    checkpoint=partial, meta=meta, collect=collected, batch=batch,
                ).strip()
                segs = [s for s in collected if s.text.strip()]
                save_segments_json(seg_json, segs, meta)
                atomic_write(cache_file, text + "\n")  # soubor existuje jen když je přepis kompletní
                partial.unlink(missing_ok=True)
                log(f"[Přepis {idx}/{total}] Hotovo za {format_duration(time.monotonic() - t0)}")
            if text:
                parts.append(text)
            per_file.append((src, segs))
    finally:
        if model is not None:
            free_model(model)
            model = None

    if not parts:
        raise RuntimeError("Whisper nevrátil žádný text (ticho nebo nerozpoznatelná řeč).")
    return "\n\n".join(parts).strip() + "\n", per_file


# --------------------------------------------------------------------------- úprava textu bez LLM


def reflow_paragraphs(text: str, max_len: int = 900, min_len: int = 120) -> str:
    """Sloučí drobné odstavce téhož mluvčího a rozdělí příliš dlouhé odstavce po větách.

    Odstavec bez štítku patří stejnému mluvčímu jako předchozí, takže slučování i dělení štítky nemění.
    """
    paras = [" ".join(p.split()) for p in re.split(r"\n\s*\n", text.strip())]
    merged: list[str] = []
    for p in paras:
        if not p:
            continue
        if (
            merged
            and not LABEL_RE.match(p)
            and (len(p) < min_len or len(merged[-1]) < min_len)
            and len(merged[-1]) + 1 + len(p) <= max_len
        ):
            merged[-1] += " " + p
        else:
            merged.append(p)

    out: list[str] = []
    for p in merged:
        if len(p) <= max_len * 1.3:
            out.append(p)
            continue
        cur = ""
        for s in SENTENCE_SPLIT_RE.split(p):
            if cur and len(cur) + 1 + len(s) > max_len:
                out.append(cur)
                cur = s
            else:
                cur = f"{cur} {s}" if cur else s
        if cur:
            out.append(cur)
    return "\n\n".join(out)


def tidy_text(text: str) -> str:
    """Začistí mezery, zdvojenou interpunkci a velké písmeno na začátku odstavce."""
    paras: list[str] = []
    for p in re.split(r"\n\s*\n", text.strip()):
        p = " ".join(p.split())
        if not p:
            continue
        p = re.sub(r"\s+([,.!?;:…])", r"\1", p)
        p = re.sub(r"([,;:])\1+", r"\1", p)
        p = re.sub(r"(?<!\.)\.\.(?!\.)", ".", p)
        p = re.sub(r",([.!?])", r"\1", p)
        m = re.match(r"(Mluvčí \d+:\s*)?(.*)", p, re.DOTALL)
        lab, body = (m.group(1) or ""), m.group(2)
        if body[:1].islower():
            body = body[0].upper() + body[1:]
        paras.append((lab.strip() + " " if lab else "") + body)
    return "\n\n".join(paras)


def speaker_name(idx: int, names: list[str] | None) -> str:
    if names and 0 < idx <= len(names) and names[idx - 1]:
        return names[idx - 1]
    return f"Mluvčí {idx}"


def format_labels(text: str, names: list[str] | None) -> str:
    """'Mluvčí 1:' -> '**Petr:**' (nebo '**Mluvčí 1:**' bez jmen) pro Markdown."""
    return LABEL_RE.sub(lambda m: f"**{speaker_name(int(m.group(1)), names)}:**", text)


def build_document(body: str, summary: str, date_str: str, names: list[str] | None, info: list[str]) -> str:
    lines = [f"# Přepis – {date_str}", ""]
    if info:
        lines += ["*" + " · ".join(info) + "*", ""]
    if summary.strip():
        if names:
            summary = re.sub(r"Mluvčí (\d+)", lambda m: speaker_name(int(m.group(1)), names), summary)
        lines += ["## Shrnutí", "", summary.strip(), ""]
    lines += ["## Přepis", "", format_labels(body.strip(), names), ""]
    return "\n".join(lines)


# --------------------------------------------------------------------------- Ollama


def ollama_models(host: str) -> set[str]:
    with urllib.request.urlopen(f"{host.rstrip('/')}/api/tags", timeout=10) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    names: set[str] = set()
    for m in data.get("models", []):
        for k in ("name", "model"):
            if m.get(k):
                names.add(m[k])
    return names


def model_present(model: str, names: set[str]) -> bool:
    return model in names or (":" not in model and f"{model}:latest" in names)


def check_ollama_ready(host: str, model: str) -> None:
    """Ověří hned na začátku, že Ollama běží a model je stažený (ne až po hodinách přepisu)."""
    try:
        names = ollama_models(host)
    except (OSError, ValueError) as exc:
        raise RuntimeError(
            f"Ollama neodpovídá na {host} ({exc}). Spusť ji: sudo systemctl enable --now ollama "
            "(nebo použij --no-polish)."
        ) from exc
    if not model_present(model, names):
        raise RuntimeError(f"Model {model} v Ollama není stažený. Spusť: ollama pull {model}")


def unload_ollama(host: str, model: str) -> None:
    """Uvolní model z RAM hned po dokončení (na 8 GB to je znát)."""
    req = urllib.request.Request(
        f"{host.rstrip('/')}/api/generate",
        data=json.dumps({"model": model, "keep_alive": 0}).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            resp.read()
    except (OSError, ValueError):
        pass


def stream_ollama(
    host: str, model: str, system_prompt: str, user_prompt: str, timeout: int,
    num_ctx: int, num_predict: int, echo: bool = True, temperature: float = 0.1,
) -> str:
    url = f"{host.rstrip('/')}/api/chat"
    payload = {
        "model": model,
        "stream": True,
        "keep_alive": "5m",
        "options": {
            "temperature": temperature,
            "top_p": 0.9,
            "repeat_penalty": 1.05,
            "num_ctx": num_ctx,
            "num_predict": num_predict,
        },
        "messages": [
            {"role": "system", "content": system_prompt},
            {"role": "user", "content": user_prompt},
        ],
    }
    if model.lower().startswith("qwen3"):
        payload["think"] = False
    req = urllib.request.Request(
        url,
        data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    chunks: list[str] = []
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            for raw_line in resp:
                line = raw_line.decode("utf-8").strip()
                if not line:
                    continue
                obj = json.loads(line)
                if obj.get("error"):
                    raise RuntimeError(f"Ollama: {obj['error']}")
                part = obj.get("message", {}).get("content", "")
                if part:
                    chunks.append(part)
                    if echo:
                        print(part, end="", flush=True)
                if obj.get("done"):
                    break
    except urllib.error.URLError as exc:
        raise RuntimeError(f"Nelze se spojit s Ollama na {host} ({exc}).") from exc
    except TimeoutError as exc:
        raise RuntimeError(f"Vypršel timeout ({timeout}s) při čtení z Ollama.") from exc

    if echo:
        print(flush=True)
    out = "".join(chunks).strip()
    if not out:
        raise RuntimeError("Ollama vrátila prázdnou odpověď.")
    return out


def cache_key(*parts: str) -> str:
    return hashlib.sha1("\x1f".join(parts).encode("utf-8")).hexdigest()[:20]


def read_cache(cache_dir: Path | None, key: str) -> str | None:
    if cache_dir is None or NO_CACHE_READ:
        return None
    f = cache_dir / f"{key}.txt"
    try:
        return f.read_text(encoding="utf-8") if f.exists() else None
    except OSError:
        return None


def write_cache(cache_dir: Path | None, key: str, text: str) -> None:
    if cache_dir is None:
        return
    try:
        cache_dir.mkdir(parents=True, exist_ok=True)
        atomic_write(cache_dir / f"{key}.txt", text)
    except OSError:
        pass


def split_blocks(text: str, max_chars: int) -> list[str]:
    """Rozdělí text na bloky ≤ max_chars po odstavcích a větách; odstavce odděluje prázdným řádkem."""
    units: list[tuple[str, bool]] = []  # (věta/část, začíná nový odstavec)
    for para in re.split(r"\n\s*\n", text.strip()):
        para = " ".join(para.split())
        if not para:
            continue
        first = True
        for sent in SENTENCE_SPLIT_RE.split(para):
            while len(sent) > max_chars:  # extrémně dlouhá "věta" – dělit po slovech
                cut = sent.rfind(" ", 0, max_chars)
                cut = cut if cut > 0 else max_chars
                units.append((sent[:cut], first))
                sent = sent[cut:].lstrip()
                first = False
            if sent:
                units.append((sent, first))
                first = False

    blocks: list[str] = []
    cur = ""
    for sent, new_para in units:
        sep = "" if not cur else ("\n\n" if new_para else " ")
        if cur and len(cur) + len(sep) + len(sent) > max_chars:
            blocks.append(cur)
            cur, sep = "", ""
        cur += sep + sent
    if cur:
        blocks.append(cur)
    return blocks


def _words(text: str) -> list[str]:
    return re.findall(r"\w+", text.lower())


def normalize_llm_output(original: str, edited: str) -> str:
    """Odstraní obal, který malé modely rády přidávají: ```bloky```, tučné štítky, úvodní větu."""
    text = edited.strip()
    text = re.sub(r"^```[^\n]*\n?|\n?```\s*$", "", text).strip()
    text = re.sub(r"^\*\*\s*(Mluvčí \d+)\s*:?\s*\*\*:?", r"\1:", text, flags=re.MULTILINE)
    text = re.sub(r"^(Mluvčí \d+)\s+:", r"\1:", text, flags=re.MULTILINE)
    lines = text.splitlines()
    if lines and PREAMBLE_RE.match(lines[0]):
        first = lines[0].strip()
        orig_lines = original.strip().splitlines()
        orig_first = orig_lines[0] if orig_lines else ""
        # odstranit jen skutečný komentář, ne první větu textu, která náhodou začíná "Jasně…"
        if (first.endswith(":") or len(first) < 60) and not PREAMBLE_RE.match(orig_first):
            text = "\n".join(lines[1:]).strip()
    return text


def accept_edit(
    original: str, edited: str, min_similarity: float, length_range: tuple[float, float] = (0.85, 1.15)
) -> tuple[bool, str, str]:
    """Ověří, že LLM neudělal z textu něco jiného. Vrací (ok, důvod, očištěný text)."""
    edited = normalize_llm_output(original, edited)
    ow, ew = _words(original), _words(edited)
    if not ew:
        return False, "prázdný výstup nebo jen komentář", edited
    if LABEL_RE.findall(edited) != LABEL_RE.findall(original):
        return False, "změněné štítky mluvčích", edited
    ratio = len(ew) / max(len(ow), 1)
    if not length_range[0] <= ratio <= length_range[1]:
        return False, f"jiná délka ({ratio:.2f}×)", edited
    sim = difflib.SequenceMatcher(None, ow, ew, autojunk=False).ratio()
    if sim < min_similarity:
        return False, f"příliš odlišný text (podobnost {sim:.2f})", edited
    return True, "", edited


def tail_context(text: str, n: int) -> str:
    """Posledních ~n znaků textu, oříznuto na hranici slova."""
    flat = " ".join(text.split())
    if len(flat) <= n:
        return flat
    t = flat[-n:]
    sp = t.find(" ")
    return t[sp + 1:] if 0 <= sp < len(t) - 1 else t


def build_edit_prompt(block: str, context: str) -> str:
    if LANG == "ru":
        task = "Отредактируй этот фрагмент текста и верни только его отредактированный вариант:"
        ctx_head = "Предыдущий текст (только для понимания контекста — не редактируй и не выводи его):"
    else:
        task = "Uprav tento blok textu a vrať jen jeho upravenou podobu:"
        ctx_head = "Předchozí text (jen pro pochopení souvislostí – neupravuj ho a nevypisuj):"
    if context:
        return f"{ctx_head}\n«…{context}»\n\n{task}\n\n{block}"
    return f"{task}\n\n{block}"


def polish_text(
    raw_text: str, host: str, model: str, max_chars: int, timeout: int,
    num_ctx: int, min_similarity: float,
    cache_dir: Path | None = None, style: str = DEFAULT_STYLE,
    context_chars: int = 300, max_blocks: int | None = None,
) -> tuple[str, int, int]:
    """Upraví text po blocích. Vrací (text, počet zamítnutých bloků, počet bloků)."""
    _, _, length_range = STYLES[style]
    edit_prompt = edit_prompt_for(style)
    blocks = split_blocks(raw_text, max_chars)
    if max_blocks:
        blocks = blocks[:max_blocks]
    total = len(blocks)
    edited_blocks: list[str] = []
    fallbacks = 0

    for idx, block in enumerate(blocks, start=1):
        pct = int((idx - 1) / max(total, 1) * 100)
        b_start = time.monotonic()
        # kontext z původního (ne upraveného) předchozího bloku -> cache nezávisí na výsledku předchozí úpravy
        context = tail_context(blocks[idx - 2], context_chars) if (idx > 1 and context_chars > 0) else ""
        key = cache_key("edit-v7", model, style, str(min_similarity), edit_prompt, context, block)
        cached = read_cache(cache_dir, key)
        if cached is not None:
            log(f"\n[Úprava {idx}/{total} | {pct}%] hotovo z minula, přeskakuji")
            edited_blocks.append(cached)
            continue
        log(f"\n[Úprava {idx}/{total} | {pct}%]")
        num_predict = max(256, min(num_ctx - 512, int(len(block) / 1.6) + 200))
        result: str | None = None
        attempts = [(context, 0.1), ("", 0.0)]  # 2. pokus: bez kontextu, deterministicky
        for a_i, (ctx, temp) in enumerate(attempts):
            edited = stream_ollama(
                host, model, edit_prompt, build_edit_prompt(block, ctx),
                timeout, num_ctx, num_predict, temperature=temp,
            )
            ok, reason, cleaned = accept_edit(block, edited, min_similarity, length_range)
            if ok:
                result = cleaned
                break
            more = a_i + 1 < len(attempts)
            log(f"[Úprava {idx}/{total}] Výstup modelu zamítnut ({reason})"
                + (", zkouším znovu…" if more else ", ponechán původní text."))
        if result is None:
            fallbacks += 1
            result = block
        edited_blocks.append(result)
        write_cache(cache_dir, key, result)
        log(f"[Úprava {idx}/{total} | {int(idx / total * 100)}%] Blok hotov za {format_duration(time.monotonic() - b_start)}")

    if fallbacks:
        log(f"Pozor: {fallbacks}/{total} bloků zůstalo bez úpravy modelem (zkus jiný model: bench-llm).")
    return "\n\n".join(edited_blocks).strip(), fallbacks, total


def bullets_only(text: str) -> str:
    """Z výstupu LLM ponechá jen odrážky a sjednotí je na '- '."""
    out = []
    for ln in text.splitlines():
        m = re.match(r"^\s*(?:[-*•]|\d+[.)])\s+(.*\S)", ln)
        if m:
            out.append("- " + m.group(1).replace("**", ""))
    return "\n".join(out) if out else text.strip()


def group_lines(lines: list[str], max_chars: int) -> list[str]:
    groups: list[str] = []
    cur = ""
    for ln in lines:
        ln = ln.strip()
        if not ln:
            continue
        if cur and len(cur) + 1 + len(ln) > max_chars:
            groups.append(cur)
            cur = ln
        else:
            cur = f"{cur}\n{ln}" if cur else ln
    if cur:
        groups.append(cur)
    return groups or [""]


def summarize(text: str, host: str, model: str, timeout: int, num_ctx: int, cache_dir: Path | None = None) -> str:
    """Shrnutí po částech ~6000 znaků, pak postupné slučování bodů (bez ořezávání)."""
    num_ctx = max(num_ctx, 8192)  # větší části = méně volání modelu
    sum_prompt, merge_rule = summary_prompts()
    parts = split_blocks(text, 6000)
    partials: list[str] = []
    for i, part in enumerate(parts, start=1):
        log(f"  shrnutí části {i}/{len(parts)}")
        key = cache_key("sum-v7", model, sum_prompt, part)
        got = read_cache(cache_dir, key)
        if got is None:
            got = bullets_only(stream_ollama(host, model, sum_prompt, f"Text:\n\n{part}",
                                             timeout, num_ctx, 500, echo=False))
            write_cache(cache_dir, key, got)
        partials.append(got)
    if len(partials) == 1:
        return partials[0]

    points = "\n".join(partials)
    for level in range(1, 5):
        groups = group_lines(points.splitlines(), 6000)
        final = len(groups) == 1
        prompt = sum_prompt + merge_rule.format(n=12 if final else 20)
        outs = []
        for j, g in enumerate(groups, start=1):
            log(f"  slučuji body {j}/{len(groups)} (úroveň {level})")
            key = cache_key("summerge-v7", model, prompt, g)
            got = read_cache(cache_dir, key)
            if got is None:
                got = bullets_only(stream_ollama(host, model, prompt, f"Body:\n\n{g}",
                                                 timeout, num_ctx, 700, echo=False))
                write_cache(cache_dir, key, got)
            outs.append(got)
        points = "\n".join(outs)
        if final:
            break
    return points


# --------------------------------------------------------------------------- příkazy


def resolve_target(raw_arg: str) -> Path:
    p = Path(raw_arg).expanduser()
    if p.exists():
        return p
    sess_candidate = SESSIONS_DIR / raw_arg
    if sess_candidate.exists():
        return sess_candidate
    raise FileNotFoundError(f"Cíl neexistuje: {raw_arg}")


def raw_path_for(md_path: Path) -> Path:
    return md_path.with_suffix(".surovy.txt")


def unique_out_path(out_dir: Path, date_str: str) -> Path:
    """prepis_DATUM.md (nebo _2, _3…), aby se nepřepsal výsledek ani surový přepis jiné nahrávky z téhož dne."""
    out_dir.mkdir(parents=True, exist_ok=True)
    idx = 1
    while True:
        suffix = "" if idx == 1 else f"_{idx}"
        candidate = out_dir / f"prepis_{date_str}{suffix}.md"
        if not candidate.exists() and not raw_path_for(candidate).exists():
            return candidate
        idx += 1


def pick_out_path(out_dir: Path, date_str: str, raw_text: str, allow_existing_md: bool = False) -> Path:
    """Jako unique_out_path, ale znovu použije název, pokud už existuje stejný surový přepis
    (opakované spuštění téže nahrávky po přerušení nevytváří _2, _3…)."""
    out_dir.mkdir(parents=True, exist_ok=True)
    idx = 1
    while True:
        suffix = "" if idx == 1 else f"_{idx}"
        md = out_dir / f"prepis_{date_str}{suffix}.md"
        raw = raw_path_for(md)
        if allow_existing_md or not md.exists():
            if not raw.exists():
                if not md.exists():
                    return md
            else:
                try:
                    if raw.read_text(encoding="utf-8") == raw_text:
                        return md
                except OSError:
                    pass
        idx += 1


def do_transcribe(target: Path, args) -> str:
    if target.is_dir():
        inputs = [s for s in seg_files(target) if s.stat().st_size >= 600]
        if not inputs:
            raise RuntimeError(f"Ve složce {target} nejsou žádné zvukové segmenty.")
        work_dir = target / f"_whisper_{model_tag(args.whisper_model)}"
    else:
        inputs = [target]
        work_dir = args.out_dir / f"_whisper_{model_tag(args.whisper_model)}_{target.stem}"

    speakers = getattr(args, "speakers", 1) or 1
    with Phase("přepis"):
        text, per_file = run_whisper_local(
            inputs, work_dir, args.whisper_model, args.threads,
            args.beam_size, args.para_gap, not args.no_cache,
            vad=not args.no_vad, vad_threshold=args.vad_threshold,
            need_segments=speakers >= 2, compute_type=args.compute_type, batch=args.batch,
        )
    if speakers >= 2:
        with Phase("mluvčí"):
            text = label_speakers(per_file, work_dir, speakers, args)
    return text


def resolve_speakers(args) -> int:
    """Počet mluvčích: --speakers, jinak dotaz v terminálu (Enter = 2), v neinteraktivním režimu 1."""
    if args.speakers is not None:
        n = args.speakers
    elif sys.stdin.isatty() and sys.stderr.isatty():
        while True:
            try:
                raw = input(
                    "Kolik lidí v rozhovoru mluví? "
                    f"[Enter = 2, 1 = jeden mluvčí bez značení, 3 a více = zadej počet, max {MAX_SPEAKERS}]: "
                ).strip()
            except EOFError:
                raw = ""
            if raw == "":
                n = 2
                break
            if raw.isdigit() and 1 <= int(raw) <= MAX_SPEAKERS:
                n = int(raw)
                break
            print(f"Zadej číslo od 1 do {MAX_SPEAKERS}, nebo jen Enter.", file=sys.stderr)
    else:
        n = 1
        log("Počet mluvčích: 1 (neinteraktivní spuštění; zadej --speakers N pro rozlišení mluvčích)")
    if not 1 <= n <= MAX_SPEAKERS:
        raise RuntimeError(f"Počet mluvčích musí být 1 až {MAX_SPEAKERS}.")
    log(f"Mluvčích: {n}" + (" (bez rozlišování)" if n == 1 else ""))
    return n


def read_source_text(target: Path) -> str:
    if target.is_dir():
        txts = sorted(target.glob("*.txt"))
        if not txts:
            raise RuntimeError(f"Ve složce {target} není žádný .txt soubor.")
        pieces = [c.read_text(encoding="utf-8").strip() for c in txts]
        return "\n\n".join(p for p in pieces if p)
    return target.read_text(encoding="utf-8")


def parse_names(args) -> list[str] | None:
    if not getattr(args, "names", None):
        return None
    return [n.strip() for n in args.names.split(",")]


def do_polish(raw_text: str, args) -> tuple[str, str]:
    """Úprava + shrnutí. Vrací (tělo, shrnutí). Model Ollama se na konci uvolní z RAM."""
    have = available_ram_gib()
    if have is not None and have < 4.0:
        log(f"Pozor: volno jen {have:.1f} GiB RAM – Ollama může swapovat. Zavři prohlížeč, nebo zvol menší model.")
    cache_dir = args.out_dir / "_cache_polish"  # i s --no-cache se ukládá, aby šlo navázat
    try:
        with Phase("úprava"):
            body, _, _ = polish_text(
                raw_text=raw_text, host=args.ollama_host, model=args.ollama_model,
                max_chars=args.max_chars, timeout=args.timeout, num_ctx=args.num_ctx,
                min_similarity=args.min_similarity if args.min_similarity is not None else STYLES[args.style][1],
                style=args.style, cache_dir=cache_dir,
            )
        body = tidy_text(body)
        summary = ""
        if not args.no_summary:
            s_start = time.monotonic()
            log("\n[Shrnutí]")
            with Phase("shrnutí"):
                summary = summarize(body, args.ollama_host, args.ollama_model, args.timeout, args.num_ctx, cache_dir)
            log(f"[Shrnutí] Hotovo za {format_duration(time.monotonic() - s_start)}")
        return body, summary
    finally:
        unload_ollama(args.ollama_host, args.ollama_model)


def doc_info(args, body: str, polished: bool, whisper: bool = True) -> list[str]:
    info = []
    if LANG != "cs":
        info.append(f"jazyk: {LANG_NAMES.get(LANG, LANG)}")
    n = len(set(LABEL_RE.findall(body)))
    if n:
        info.append(f"mluvčích: {n}")
    if whisper:
        info.append(f"přepis: {model_tag(args.whisper_model)}")
    if polished:
        info.append(f"úprava: {args.ollama_model} ({args.style})")
    return info


def bench_one(name: str, compute_type: str, clip: Path, args, prompt: str) -> tuple[float, float, str]:
    """Načte model, přepíše vzorek a vrátí se; model zaniká s koncem funkce (uvolní se RAM)."""
    t_load = time.monotonic()
    model = load_whisper(name, args.threads, compute_type)
    load_s = time.monotonic() - t_load
    t0 = time.monotonic()
    text = transcribe_file(model, clip, args.beam_size, args.para_gap, prompt,
                           not args.no_vad, args.vad_threshold, batch=args.batch)
    return load_s, time.monotonic() - t0, text


def cmd_bench(args) -> int:
    src = Path(args.audio).expanduser()
    if not src.exists():
        raise FileNotFoundError(f"Soubor neexistuje: {src}")
    if not shutil.which("ffmpeg"):
        raise RuntimeError("Pro bench je potřeba ffmpeg.")
    args.out_dir.mkdir(parents=True, exist_ok=True)
    prompt = load_initial_prompt()
    with tempfile.TemporaryDirectory() as tmp:
        clip = Path(tmp) / "vzorek.wav"
        subprocess.run(
            ["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-ss", str(args.start), "-i", str(src),
             "-t", str(args.seconds), "-ac", "1", "-ar", "16000", str(clip)],
            check=True, stdin=subprocess.DEVNULL,
        )
        results = []
        for spec in [m.strip() for m in args.models.split(",") if m.strip()]:
            name, _, ct = spec.partition("@")
            ct = ct or args.compute_type
            try:
                load_s, run_s, text = bench_one(name, ct, clip, args, prompt)
            except Exception as exc:  # noqa: BLE001 – chybějící model nemá shodit celý bench
                log(f"[bench] {spec}: přeskočeno – {exc}")
                continue
            gc.collect()
            out = args.out_dir / f"bench_{model_tag(name)}_{ct}.txt"
            out.write_text(text + "\n", encoding="utf-8")
            results.append((f"{Path(name).name}@{ct}", load_s, run_s, run_s / args.seconds, out, len(_words(text))))
    print("\nModel                     načtení    přepis     × real-time   slov   výstup")
    for name, load_s, run_s, rtf, out, nwords in results:
        print(f"{name[:24]:<24} {format_duration(load_s):>8} {format_duration(run_s):>9} {rtf:>10.2f}× {nwords:>7}   {out}")
    print(f"\n(× real-time = kolikrát déle trvá přepis oproti délce nahrávky; vzorek {args.seconds}s od {args.start}s)")
    if any(r[5] < args.seconds / 10 for r in results):
        print("Pozor: velmi málo slov – vzorek je nejspíš ticho. Zkus jiný začátek: --start 300")
    return 0


def cmd_bench_llm(args) -> int:
    src = Path(args.source).expanduser()
    if not src.exists():
        raise FileNotFoundError(f"Soubor neexistuje: {src}")
    text = reflow_paragraphs(src.read_text(encoding="utf-8"))
    try:
        present = ollama_models(args.ollama_host)
    except (OSError, ValueError) as exc:
        raise RuntimeError(f"Ollama neodpovídá na {args.ollama_host} ({exc}).") from exc
    args.out_dir.mkdir(parents=True, exist_ok=True)
    sample = "\n\n".join(split_blocks(text, args.max_chars)[: args.blocks])
    (args.out_dir / "bench_llm_original.md").write_text(sample + "\n", encoding="utf-8")
    min_sim = args.min_similarity if args.min_similarity is not None else STYLES[args.style][1]
    results = []
    for model in [m.strip() for m in args.models.split(",") if m.strip()]:
        if not model_present(model, present):
            log(f"[bench-llm] {model}: není stažený, přeskočeno (ollama pull {model})")
            continue
        log(f"\n[bench-llm] ===== {model} =====")
        t0 = time.monotonic()
        try:
            body, fb, total = polish_text(text, args.ollama_host, model, args.max_chars, args.timeout,
                                          args.num_ctx, min_sim, None, args.style, max_blocks=args.blocks)
        except RuntimeError as exc:
            log(f"[bench-llm] {model}: chyba – {exc}")
            continue
        finally:
            unload_ollama(args.ollama_host, model)
        took = time.monotonic() - t0
        out = args.out_dir / f"bench_llm_{model_tag(model)}.md"
        out.write_text(tidy_text(body) + "\n", encoding="utf-8")
        results.append((model, took, took / max(total, 1), fb, total, out))
    print("\nModel                  celkem     na blok   zamítnuto   výstup")
    for model, took, per, fb, total, out in results:
        print(f"{model[:20]:<20} {format_duration(took):>8} {format_duration(per):>10} {fb:>6}/{total:<4}   {out}")
    print(f"\nPorovnej výstupy s {args.out_dir / 'bench_llm_original.md'} – rozhoduje, který text se ti čte nejlépe.")
    return 0


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="diktuj-lokal",
        description="Lokální přepis audia (faster-whisper) a úprava textu přes Ollama.",
    )
    p.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR, help=f"Výstupní složka (výchozí: {DEFAULT_OUT_DIR})")
    p.add_argument("--ollama-host", default=DEFAULT_OLLAMA_HOST)
    p.add_argument("--ollama-model", default=None,
                   help=f"Model v Ollama pro úpravu a shrnutí (výchozí: {FAST_OLLAMA_MODEL}, je-li stažený, jinak {DEFAULT_OLLAMA_MODEL})")
    p.add_argument("--whisper-model", default=DEFAULT_WHISPER_MODEL,
                   help="small | medium | large-v3-turbo | large-v3 | název složky v ~/.local/share/diktuj/models (např. czechspeech) | cesta k CT2 modelu")
    p.add_argument("--compute-type", choices=["int8", "int16", "float32"], default=DEFAULT_COMPUTE_TYPE,
                   help="Výpočetní typ Whisperu na CPU (na procesorech bez AVX2 bývá float32 rychlejší – ověř příkazem bench)")
    p.add_argument("--threads", type=int, default=None,
                   help="Počet CPU vláken pro Whisper a mluvčí (výchozí: počet fyzických jader, zjistí se sám)")
    p.add_argument("--beam-size", type=int, default=None,
                   help="Beam search (výchozí: 5, na procesoru se 2 jádry 3; 1–2 rychlejší, 5 kvalitnější)")
    p.add_argument("--batch", type=int, default=1,
                   help="Dávkové zpracování Whisperu (např. 4); na CPU může zrychlit, ověř příkazem bench")
    p.add_argument("--para-gap", type=float, default=1.5, help="Pauza (s), po které začne nový odstavec")
    p.add_argument("--no-vad", action="store_true", help="Vypnout filtr řeči (VAD); pomůže u velmi tichých nahrávek")
    p.add_argument("--vad-threshold", type=float, default=0.35, help="Citlivost VAD (nižší = citlivější, výchozí 0.35)")
    p.add_argument("--no-cache", action="store_true",
                   help="Nepoužít staré výsledky (nové se ukládají – po přerušení spusť stejný příkaz BEZ --no-cache)")
    p.add_argument("--max-chars", type=int, default=1000, help="Max. znaků na blok při úpravě v Ollama")
    p.add_argument("--num-ctx", type=int, default=4096, help="Kontextové okno Ollama")
    p.add_argument("--min-similarity", type=float, default=None,
                   help="Minimální podobnost upraveného bloku s originálem (výchozí 0.80 u doslovny, 0.50 u citelny)")
    p.add_argument("--language", choices=LANGUAGES, default="cs",
                   help="Jazyk nahrávky: cs (výchozí), ru = ruština, mix = čeština i ruština v jedné nahrávce, auto")
    p.add_argument("--style", choices=list(STYLES), default=DEFAULT_STYLE,
                   help="citelny (výchozí) = čitelný text bez vycpávek a se složenými větami; doslovny = jen interpunkce a zjevné chyby")
    p.add_argument("--speakers", type=int, default=None,
                   help="Počet mluvčích (1 = bez rozlišování, 2 a více = štítky Mluvčí N). Bez volby se zeptá v terminálu.")
    p.add_argument("--names", default=None,
                   help='Jména mluvčích v pořadí, v jakém poprvé promluví, např. "Petr,Jana" (jen ve výsledném .md)')
    p.add_argument("--diar-method", choices=DIAR_METHODS, default="rychly",
                   help="rychly (výchozí) = otisk hlasu pro každý úsek z Whisperu, ukládá se po souborech; "
                        "pyannote = původní pomalejší metoda")
    p.add_argument("--diar-embedding", choices=list(DIAR_EMBEDDINGS), default=DEFAULT_DIAR_EMBEDDING,
                   help="Model hlasů pro rozlišení mluvčích")
    p.add_argument("--timeout", type=int, default=600, help="Timeout čtení z Ollama v sekundách (pomalé CPU = víc)")

    sub = p.add_subparsers(dest="command", required=True)

    p_tr = sub.add_parser("transcribe", help="Přepíše nahrávku/session na surový text")
    p_tr.add_argument("target", help="Audio soubor nebo název/cesta session")
    p_tr.add_argument("--raw-out", type=Path, default=None, help="Kam uložit surový přepis")

    p_po = sub.add_parser("polish", help="Upraví existující text/přepis přes Ollama")
    p_po.add_argument("source", help="Textový soubor nebo session")
    p_po.add_argument("-o", "--output", type=Path, default=None)
    p_po.add_argument("--no-summary", action="store_true")

    p_run = sub.add_parser("run", help="Přepis audia + úprava textu")
    p_run.add_argument("target", help="Audio soubor nebo název/cesta session")
    p_run.add_argument("-o", "--output", type=Path, default=None)
    p_run.add_argument("--no-summary", action="store_true", help="Vynechá shrnutí")
    p_run.add_argument("--no-polish", action="store_true", help="Bez LLM: uloží jen přepis z Whisperu")

    sub.add_parser("setup-diarization", help="Stáhne modely pro rozlišení mluvčích")

    p_b = sub.add_parser("bench", help="Porovná modely Whisperu na vzorku nahrávky")
    p_b.add_argument("audio", help="Audio soubor")
    p_b.add_argument("--seconds", type=int, default=120, help="Délka vzorku (výchozí 120 s)")
    p_b.add_argument("--start", type=int, default=0, help="Odkud vzorek začít, v sekundách (výchozí 0)")
    p_b.add_argument("--models", default=f"{DEFAULT_WHISPER_MODEL}@int8,{DEFAULT_WHISPER_MODEL}@float32,large-v3-turbo@int8",
                     help="Seznam modelů oddělený čárkou, volitelně s výpočetním typem: model@int8, model@float32")

    p_bl = sub.add_parser("bench-llm", help="Porovná modely Ollama na začátku surového přepisu")
    p_bl.add_argument("source", help="Surový přepis (.surovy.txt)")
    p_bl.add_argument("--models", default="gemma3:4b,aya-expanse:8b,qwen3:4b", help="Modely Ollama oddělené čárkou")
    p_bl.add_argument("--blocks", type=int, default=3, help="Kolik bloků textu zkusit (výchozí 3)")
    return p


def main() -> int:
    start_ts = time.monotonic()
    global NO_CACHE_READ, LANG
    for stream in (sys.stdout, sys.stderr):  # Windows: výpis do souboru jinak padá na „…“, „→“ apod.
        try:
            stream.reconfigure(encoding="utf-8", errors="replace")
        except (AttributeError, ValueError):
            pass
    args = build_parser().parse_args()
    lower_priority()
    NO_CACHE_READ = bool(getattr(args, "no_cache", False))
    LANG = getattr(args, "language", "cs") or "cs"
    if LANG != "cs":
        log(f"Jazyk nahrávky: {LANG_NAMES[LANG]}")
    if args.threads is None:
        args.threads = default_threads()
    if getattr(args, "beam_size", None) is None:
        args.beam_size = 3 if cpu_info()["physical"] <= 2 else 5
    if getattr(args, "ollama_model", None) is None:
        args.ollama_model = DEFAULT_OLLAMA_MODEL
        try:
            if model_present(FAST_OLLAMA_MODEL, ollama_models(args.ollama_host)):
                args.ollama_model = FAST_OLLAMA_MODEL
        except (OSError, ValueError):
            pass
    if args.command in ("transcribe", "run", "bench"):
        ci = cpu_info()
        log(f"CPU: {ci['model'] or '?'} – {ci['physical']} jádra / {ci['logical']} vláken, "
            f"AVX2 {'ano' if ci['avx2'] else 'ne'} → Whisper: {args.threads} vlákna, {args.compute_type}, beam {args.beam_size}")
    if NO_CACHE_READ and args.command in ("transcribe", "run", "polish"):
        log("--no-cache: staré výsledky se nepoužijí. Když běh přerušíš, navaž stejným příkazem BEZ --no-cache.")

    def elapsed() -> str:
        return format_duration(time.monotonic() - start_ts)

    try:
        if args.command == "bench":
            return cmd_bench(args)
        if args.command == "bench-llm":
            return cmd_bench_llm(args)
        if args.command == "setup-diarization":
            return cmd_setup_diarization(args)

        target = resolve_target(args.target if hasattr(args, "target") else args.source)
        date_str = recording_date_str(target)
        names = parse_names(args)
        will_polish = args.command == "polish" or (args.command == "run" and not args.no_polish)

        # všechny kontroly hned na začátku, ne až po hodinách přepisu
        if args.command in ("transcribe", "run"):
            if args.whisper_model == DEFAULT_WHISPER_MODEL and not (MODELS_DIR / DEFAULT_WHISPER_MODEL).is_dir():
                log(f"Model {DEFAULT_WHISPER_MODEL} není v {MODELS_DIR}, používám large-v3-turbo (stáhne se sám).")
                args.whisper_model = "large-v3-turbo"
            if LANG != "cs" and "czechspeech" in args.whisper_model.lower():
                log(f"Jazyk {LANG_NAMES[LANG]}: český model {args.whisper_model} se nehodí, používám large-v3-turbo.")
                args.whisper_model = "large-v3-turbo"
            check_whisper_model(args.whisper_model)
            args.speakers = resolve_speakers(args)
            if args.speakers >= 2:
                check_diarization_ready(args.diar_embedding, args.diar_method)
        if will_polish:
            check_ollama_ready(args.ollama_host, args.ollama_model)

        if args.command == "transcribe":
            raw_text = do_transcribe(target, args)
            raw_path = args.raw_out or raw_path_for(pick_out_path(args.out_dir, date_str, raw_text, allow_existing_md=True))
            raw_path.parent.mkdir(parents=True, exist_ok=True)
            raw_path.write_text(raw_text, encoding="utf-8")
            log(f"Surový přepis uložen: {raw_path} (trvalo {elapsed()})")
            log(f"Časy: {phases_summary()}")
            send_notification("diktuj-lokal: přepis hotov", f"{raw_path.name} ({elapsed()})")
            return 0

        if args.command == "polish":
            out_file = args.output or unique_out_path(args.out_dir, date_str)
            out_file.parent.mkdir(parents=True, exist_ok=True)
            raw_text = read_source_text(target)
            if not raw_text.strip():
                raise RuntimeError("Vstupní text je prázdný.")
            body, summary = do_polish(reflow_paragraphs(raw_text), args)
            doc = build_document(body, summary, date_str, names, doc_info(args, body, True, whisper=False))
            out_file.write_text(doc, encoding="utf-8")
            log(f"Hotovo: {out_file} (trvalo {elapsed()})")
            log(f"Časy: {phases_summary()}")
            send_notification("diktuj-lokal: úprava hotova", f"{out_file.name} ({elapsed()})")
            return 0

        if args.command == "run":
            raw_text = do_transcribe(target, args)
            out_file = args.output or pick_out_path(args.out_dir, date_str, raw_text)
            out_file.parent.mkdir(parents=True, exist_ok=True)
            raw_path = raw_path_for(out_file)
            raw_path.write_text(raw_text, encoding="utf-8")
            log(f"Surový přepis uložen: {raw_path}")
            prepared = reflow_paragraphs(raw_text)
            if args.no_polish:
                body, summary = tidy_text(prepared), ""
            else:
                send_notification("diktuj-lokal: přepis hotov", f"{raw_path.name} ({elapsed()}), upravuji text…")
                body, summary = do_polish(prepared, args)
            doc = build_document(body, summary, date_str, names, doc_info(args, body, not args.no_polish))
            out_file.write_text(doc, encoding="utf-8")
            log(f"Hotovo: {out_file} (trvalo {elapsed()})")
            log(f"Časy: {phases_summary()}")
            send_notification("diktuj-lokal: vše hotovo", f"{out_file.name} ({elapsed()})")
            return 0

    except KeyboardInterrupt:
        hint = " BEZ --no-cache" if NO_CACHE_READ else ""
        log(f"Přerušeno uživatelem. Hotové části jsou uložené – spusť stejný příkaz{hint} a naváže, kde skončil.")
        return 130
    except (FileNotFoundError, RuntimeError, subprocess.CalledProcessError, OSError) as exc:
        log(f"Chyba ({elapsed()}): {exc}")
        send_notification("diktuj-lokal: chyba", f"{exc} ({elapsed()})")
        return 1

    return 2


if __name__ == "__main__":
    raise SystemExit(main())
