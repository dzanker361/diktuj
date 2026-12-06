# Diktuj

Nahrávání v telefonu → automatický přepis na počítači s Arch Linuxem. Lokálně a zdarma.

```
telefon ──(Wi-Fi)──▶ diktuj receive ──▶ okénko „Kolik lidí mluví?“ ──▶ diktuj-lokal ──▶ ~/Diktovani/_prepsane/prepis_*.md
  ● jedno tlačítko       (port 8765)        (jediné potvrzení, Enter)     Whisper + mluvčí + Ollama
```

- **Telefon**: jedno velké tlačítko nahrává (i se zamčenou obrazovkou). Po zastavení se nahrávka sama
  pošle na vybraný počítač. Aplikace si pamatuje **více počítačů** (např. Stolní a Notebook) a v síti je
  najde sama. Ručně se vkládá jen token, a to jen jednou. Když se počítači změní IP adresa, aplikace ho
  dohledá sama. U každé nahrávky ukazuje stav: čeká na odeslání → potvrď na počítači → ve frontě →
  přepisuje se → hotovo.
- **Nahrávky z jiných aplikací** (diktafon, WhatsApp…): Sdílet → Diktuj.
- **Počítač**: po přijetí se jednou zeptá okénkem (počet mluvčích 1–5, Enter = přepsat). Pak už vše
  proběhne samo: přepis, rozlišení mluvčích, úprava textu a shrnutí. Přepisy se řadí do fronty, takže
  nikdy neběží dva najednou.

**Hotové soubory ke stažení:** po každém `git push` GitHub sestaví `Diktuj.apk` (telefon) a `DiktujSetup.exe`
(Windows – instalátor s průvodcem, česky i rusky) a zveřejní je v sekci **Releases → latest**.
Návod pro začátečníky (CZ/RU): `windows/README_WINDOWS.md`. Pokud je repozitář soukromý, stažení vyžaduje
přihlášení na GitHub – soubory pak kolegům pošli přímo.

## 1) Počítač (udělej na každém počítači, kam chceš posílat)

Předpoklad: `diktuj-lokal` je nainstalovaný a funguje (viz hlavička `arch/diktuj-lokal`).
Novější verze je v této složce: `arch/diktuj-lokal`.

```bash
sudo pacman -S --needed ffmpeg tk libnotify
mkdir -p ~/.local/bin ~/.config/diktuj ~/.config/systemd/user
install -m 755 arch/diktuj ~/.local/bin/diktuj
cp arch/diktuj-receiver.service ~/.config/systemd/user/

# volitelně novější diktuj-lokal (pak znovu nastav první řádek na Python z venv):
sudo install -m 755 arch/diktuj-lokal /usr/local/bin/diktuj-lokal
sudo sed -i "1s|.*|#!$HOME/.local/share/diktuj/venv/bin/python|" /usr/local/bin/diktuj-lokal

diktuj token                       # vytvoří token, vypíše jméno počítače a adresu
systemctl --user daemon-reload
systemctl --user enable --now diktuj-receiver
systemctl --user restart diktuj-receiver   # po aktualizaci skriptu
```

**Firewall:** povol z domácí sítě TCP i UDP port 8765. UDP slouží k tomu, aby telefon počítač našel.
V `/etc/nftables.conf`, v pravidlech `input`:

```
tcp dport 8765 ip saddr 192.168.0.0/16 accept
udp dport 8765 ip saddr 192.168.0.0/16 accept
```

Pak `sudo systemctl reload nftables`. Bez pravidla pro UDP aplikace počítač nenajde sama, ale adresa
jde zadat ručně.

### Nastavení `~/.config/diktuj/config.ini`

```ini
[diktuj]
name = Stolní                 # jméno počítače v telefonu (jinak hostname)
speakers = 2                  # předvolený počet mluvčích v okénku
language = cs                 # předvolený jazyk: cs | ru | mix (čeština i ruština)
confirm = dialog              # dialog = okénko | auto = přepíše hned bez ptaní | notify = jen upozorní
diktuj_lokal_args =           # další volby pro diktuj-lokal, např. --names "Petr,Jana"
memory_max =                  # např. 5G – limit RAM pro přepis
listen_port = 8765
```

Okénko potřebuje znát displej. Unit má nastavené `DISPLAY=:0` a `XAUTHORITY=~/.Xauthority`. Když okénko
nejde zobrazit, přijde notifikace a nahrávku přepíšeš příkazem `diktuj inbox`. Výsledky jsou
v `~/Diktovani/_prepsane/`. Kdyby přepis selhal, log je v `~/.local/share/diktuj/sessions/<nahrávka>/diktuj-lokal.log`.

Další příkazy: `diktuj inbox` (nepřepsané a odložené nahrávky), `diktuj status`.
Nahrávání přímo na počítači klávesovou zkratkou (`diktuj`) funguje jako dřív.

## 2) Android: sestavení APK přes GitHub

```bash
git add -A && git commit -m "Diktuj 2.0: více počítačů, diktuj-lokal, gruvbox" && git push
```

Na GitHubu: **Actions** → **Build APK** → **Artifacts** → `diktuj-apk`. ZIP rozbal, `app-debug.apk`
pošli do telefonu (KDE Connect) a nainstaluj přes starou verzi. Podpis je stejný, takže dosavadní adresa
a token se převedou jako první počítač.

## 3) Telefon

1. Klepni na **+** → aplikace sama hledá počítače v síti → klepni na nalezený počítač → na počítači
   vyskočí okénko se stejným kódem → **Povolit**. Token se přenese sám (ručně ho jde zadat přes
   „Zadat token ručně“). Totéž pro druhý počítač.
2. Klepnutím na štítek počítače nahoře vybereš, kam se posílá. Tečka vpravo nahoře ukazuje, jestli je
   vybraný počítač dostupný.
3. Sekce **Počítače**: u každého počítače je stav spojení a adresa. Klepnutím na kartu počítač upravíš
   nebo smažeš. **Najít v síti** projde Wi-Fi a opraví adresy uložených počítačů, které změnily IP, a nové
   počítače nabídne k přidání. Totéž aplikace dělá sama, když se připojíš k Wi-Fi nebo když počítač
   přestane odpovídat. Pozná ho podle otisku, ne podle IP adresy.
4. Velké tlačítko = nahrávat / zastavit. Nahrávka se pošle sama, jakmile je telefon na Wi-Fi a počítač
   odpovídá. Když počítač není dostupný, telefon to zkouší znovu každých pár minut.
5. Jednorázově (Xiaomi): rozbal **Nastavení telefonu** dole v aplikaci → výjimka z úspory baterie +
   autostart. Kartu aplikace v přehledu aplikací zamkni.

Nahrávat jde i dlaždicí v rychlém nastavení (tažení dolů → Upravit → Diktuj).

**Bezpečnost:** komunikace v domácí síti je nešifrované HTTP chráněné tokenem. Hledání v síti token
neprozradí: počítač odpovídá jen jménem a portem. Port 8765 nevystavuj do internetu.
