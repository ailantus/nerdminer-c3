#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
NerdMiner-C3 Telegram takip botu
==================================
Yerel ağdaki NerdMiner kartlarını (ESP32 / ESP32-C3 / ESP8266) HTTP /stats
üzerinden okur ve durumlarını Telegram'a bildirir.

Özellikler:
  - /24 ağını tarar, kartları otomatik bulur (yeni kartları da ekler)
  - Belirli aralıkla özet mesaj gönderir (varsayılan 300 sn)
  - Kart çevrimdışı/çevrimiçi olunca, yeni kart bulununca veya firmware
    sürümü değişince anında uyarı gönderir
  - Telegram komutları: /durum  /kartlar  /tara  /yardim

Kullanım:
  python3 tools/telegram_watch.py --token <BOT_TOKEN> --chat-id <CHAT_ID>
  veya ortam değişkenleri: TELEGRAM_BOT_TOKEN, TELEGRAM_CHAT_ID
  Ek seçenekler: --interval 300 --scan-every 300 --poll 15 --subnet 192.168.1

Windows: py tools\\telegram_watch.py --token ... --chat-id ...
Gerekli: Python 3 (ek kurulum yok – sadece standart kütüphane)
"""
import argparse
import json
import os
import socket
import sys
import time
import urllib.request
from concurrent.futures import ThreadPoolExecutor

API = "https://api.telegram.org/bot"
CHIP_NAMES = {1: "ESP32", 2: "ESP32-C3", 3: "ESP8266"}


def log(msg):
    print("[%s] %s" % (time.strftime("%H:%M:%S"), msg), flush=True)


# ---------------------------------------------------------------------------
# Ağ yardımcıları
# ---------------------------------------------------------------------------
def local_ipv4():
    """Bu bilgisayarın yerel IPv4 adresi (örn. 192.168.1.148)."""
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            s.connect(("8.8.8.8", 80))
            ip = s.getsockname()[0]
        finally:
            s.close()
        if ip and not ip.startswith("127."):
            return ip
    except OSError:
        pass
    try:
        host = socket.gethostbyname(socket.gethostname())
        if host and not host.startswith("127."):
            return host
    except OSError:
        pass
    return None


def fetch_stats(ip, timeout=1.5):
    """Kartın /stats JSON'unu okur; geçersizse None."""
    try:
        req = urllib.request.Request(
            "http://%s/stats" % ip, headers={"User-Agent": "NerdMiner-Telegram/1.0"}
        )
        with urllib.request.urlopen(req, timeout=timeout) as r:
            text = r.read().decode("utf-8", "replace").strip()
        if not text.startswith("{"):
            return None
        d = json.loads(text)
        if not isinstance(d, dict):
            return None
        if not (d.get("chip") or d.get("mac")):
            return None
        return d
    except Exception:
        return None


def scan_subnet(prefix, timeout=1.5, workers=64):
    """prefix.1 .. prefix.254 arasını tarar; {ip: stats} döner."""
    ips = ["%s.%d" % (prefix, i) for i in range(1, 255)]

    def probe(ip):
        st = fetch_stats(ip, timeout)
        return (ip, st) if st else None

    found = {}
    with ThreadPoolExecutor(max_workers=workers) as ex:
        for res in ex.map(probe, ips):
            if res:
                found[res[0]] = res[1]
    return found


# ---------------------------------------------------------------------------
# Telegram API
# ---------------------------------------------------------------------------
def tg_call(token, method, params=None, timeout=20, retries=3):
    url = API + token + "/" + method
    data = json.dumps(params or {}).encode("utf-8")
    last_err = None
    for attempt in range(1, retries + 1):
        try:
            req = urllib.request.Request(
                url, data=data, headers={"Content-Type": "application/json"}
            )
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return json.loads(r.read().decode("utf-8", "replace"))
        except Exception as e:
            last_err = e
            if attempt < retries:
                time.sleep(1.0)
    log("Telegram %s hatası: %s" % (method, last_err))
    return None


def send_message(token, chat_id, text):
    text = text[:4000]
    res = tg_call(token, "sendMessage", {"chat_id": chat_id, "text": text})
    if res and res.get("ok"):
        log("Telegram'a gönderildi (%d karakter)" % len(text))
    else:
        log("Telegram gönderilemedi: %s" % (res,))
    return res


def get_updates(token, offset, timeout=5):
    res = tg_call(
        token,
        "getUpdates",
        {"offset": offset, "timeout": timeout, "allowed_updates": ["message"]},
        timeout=timeout + 10,
    )
    if res and res.get("ok"):
        return res.get("result") or []
    return []


# ---------------------------------------------------------------------------
# Biçimlendirme
# ---------------------------------------------------------------------------
def fmt_hashrate(kh):
    try:
        kh = float(kh)
    except (TypeError, ValueError):
        return "?"
    if kh >= 1000:
        return "%.2f MH/s" % (kh / 1000.0)
    return "%.1f kH/s" % kh


def fmt_uptime(sec):
    try:
        sec = int(sec)
    except (TypeError, ValueError):
        return "?"
    if sec >= 86400:
        return "%dg %02dsa" % (sec // 86400, (sec % 86400) // 3600)
    if sec >= 3600:
        return "%dsa %02ddk" % (sec // 3600, (sec % 3600) // 60)
    return "%ddk %02dsn" % (sec // 60, sec % 60)


def state_icon(d):
    if d is None:
        return "🔴"
    if int(d.get("state", 0)) == 2 and int(d.get("pc", 0)) == 1:
        return "🟢"
    if int(d.get("state", 0)) == 1:
        return "🟡"
    return "⚪"


def card_label(ip, d):
    name = (d or {}).get("name") or (d or {}).get("chip") or "?"
    return "%s (%s)" % (ip, name)


def one_line(ip, d, online):
    if not online or d is None:
        return "🔴 %s · çevrimdışı" % ip
    return (
        "%s %s · %s · v%s\n"
        "   %s · %s · pay %s/%s (red %s) · %s · %s dBm · %s"
        % (
            state_icon(d),
            ip,
            d.get("name") or d.get("chip") or "?",
            d.get("fw") or "?",
            "Havuzda ✔" if int(d.get("pc", 0)) == 1 else "Havuz yok",
            fmt_hashrate(d.get("hr", 0)),
            d.get("vd", 0),
            d.get("sh", 0),
            d.get("rj", 0),
            ("%d°C" % int(d.get("t", 0))) if float(d.get("t", 0) or 0) > 0 else "-",
            d.get("rssi", "?"),
            fmt_uptime(d.get("up", 0)),
        )
    )


def build_summary(cards):
    online = sum(1 for c in cards.values() if c["online"])
    lines = [
        "📊 NerdMiner-C3 takip · %s" % time.strftime("%H:%M:%S"),
        "Kart: %d (çevrimiçi %d, çevrimdışı %d)"
        % (len(cards), online, len(cards) - online),
        "",
    ]
    for ip in sorted(cards, key=lambda k: (cards[k]["stats"] or {}).get("mac", k)):
        c = cards[ip]
        lines.append(one_line(ip, c["stats"], c["online"]))
    if not cards:
        lines.append("Henüz kart bulunamadı. Aynı ağda olduğunuzdan emin olun.")
    return "\n".join(lines)


def build_card_list(cards):
    lines = ["🗂 Kartlar (%d):" % len(cards)]
    for ip in sorted(cards, key=lambda k: (cards[k]["stats"] or {}).get("mac", k)):
        c = cards[ip]
        d = c["stats"] or {}
        lines.append(
            "%s · %s · %s · MAC %s · v%s · %s"
            % (
                ip,
                d.get("name") or d.get("chip") or "?",
                d.get("chip") or "?",
                d.get("mac") or "?",
                d.get("fw") or "?",
                "çevrimiçi" if c["online"] else "çevrimdışı",
            )
        )
    return "\n".join(lines)


def build_help():
    return (
        "NerdMiner-C3 takip botu komutları:\n"
        "/durum – tüm kartların anlık durumu\n"
        "/kartlar – kart listesi (IP, model, çip, MAC, sürüm)\n"
        "/tara – ağı şimdi tara\n"
        "/yardim – bu mesaj"
    )


# ---------------------------------------------------------------------------
# Ana döngü
# ---------------------------------------------------------------------------
def main():
    ap = argparse.ArgumentParser(description="NerdMiner-C3 Telegram takip botu")
    ap.add_argument("--token", default=os.environ.get("TELEGRAM_BOT_TOKEN", ""),
                    help="Telegram bot token (veya TELEGRAM_BOT_TOKEN)")
    ap.add_argument("--chat-id", default=os.environ.get("TELEGRAM_CHAT_ID", ""),
                    help="Telegram sohbet ID (veya TELEGRAM_CHAT_ID)")
    ap.add_argument("--subnet", default="", help="Ağ öneki, örn. 192.168.1 (boşsa otomatik)")
    ap.add_argument("--interval", type=int, default=300, help="Özet mesaj aralığı (sn, varsayılan 300)")
    ap.add_argument("--scan-every", type=int, default=300, help="Ağ tarama aralığı (sn, varsayılan 300)")
    ap.add_argument("--poll", type=int, default=15, help="Kart sorgulama aralığı (sn, varsayılan 15)")
    ap.add_argument("--once", action="store_true", help="Bir kez özet gönderip çık")
    args = ap.parse_args()

    token = args.token.strip()
    chat_id = args.chat_id.strip()
    if not token or not chat_id:
        print("HATA: --token ve --chat-id gerekli (veya TELEGRAM_BOT_TOKEN / TELEGRAM_CHAT_ID ortam değişkenleri).")
        sys.exit(2)

    prefix = args.subnet.strip().rstrip(".")
    if not prefix:
        lip = local_ipv4()
        if not lip:
            print("HATA: yerel IP bulunamadı; --subnet 192.168.1 gibi belirtin.")
            sys.exit(2)
        prefix = lip.rsplit(".", 1)[0]
        log("Yerel ağ: %s.0/24 (bu cihaz: %s)" % (prefix, lip))

    log("Telegram takip botu başlıyor · bot: %s · sohbet: %s" % (token.split(":")[0], chat_id))

    cards = {}  # ip -> {stats, online, last_ok, misses}
    offset = 0
    last_scan = 0.0
    last_summary = 0.0
    first_scan = True
    started = time.time()

    def update_card(ip, st, now, announce_new=True):
        old = cards.get(ip)
        if old is None:
            cards[ip] = {"stats": st, "online": True, "last_ok": now, "misses": 0}
            if st:
                log("Yeni kart: %s · %s · v%s" % (ip, st.get("name") or st.get("chip"), st.get("fw")))
                if announce_new:
                    send_message(token, chat_id,
                                 "🆕 Yeni kart bulundu: %s · %s · v%s"
                                 % (card_label(ip, st), st.get("chip") or "?", st.get("fw") or "?"))
            return
        was_online = old["online"]
        old_fw = (old["stats"] or {}).get("fw")
        if st is not None:
            new_fw = st.get("fw")
            old["stats"] = st
            old["online"] = True
            old["last_ok"] = now
            old["misses"] = 0
            if not was_online:
                log("Kart geri geldi: %s" % ip)
                send_message(token, chat_id,
                             "🟢 Kart geri geldi: %s · %s · pay %s/%s"
                             % (card_label(ip, st), fmt_hashrate(st.get("hr", 0)),
                                st.get("vd", 0), st.get("sh", 0)))
            if old_fw and new_fw and old_fw != new_fw:
                log("Firmware değişti: %s %s -> %s" % (ip, old_fw, new_fw))
                send_message(token, chat_id,
                             "🔄 Firmware güncellendi: %s  v%s → v%s"
                             % (card_label(ip, st), old_fw, new_fw))
        else:
            old["misses"] += 1
            if old["misses"] >= 3 and was_online:
                old["online"] = False
                log("Kart çevrimdışı: %s" % ip)
                send_message(token, chat_id,
                             "🔴 Kart çevrimdışı: %s (son görülme %s)"
                             % (card_label(ip, old["stats"]),
                                time.strftime("%H:%M:%S", time.localtime(old["last_ok"]))))

    while True:
        now = time.time()

        # 1) Periyodik ağ taraması (yeni kartları / IP değişimlerini yakalar)
        if now - last_scan >= args.scan_every or not cards:
            log("Ağ taranıyor: %s.0/24" % prefix)
            found = scan_subnet(prefix, timeout=1.5)
            log("Tarama bitti: %d kart yanıt verdi" % len(found))
            for ip, st in found.items():
                update_card(ip, st, time.time(), announce_new=not first_scan)
            first_scan = False
            last_scan = time.time()
        else:
            # 2) Bilinen kartları sorgula
            for ip in list(cards.keys()):
                st = fetch_stats(ip, timeout=2.0)
                update_card(ip, st, time.time())

        # 3) Periyodik özet
        if args.once:
            send_message(token, chat_id, build_summary(cards))
            return
        if now - last_summary >= args.interval:
            send_message(token, chat_id, build_summary(cards))
            last_summary = now

        # 4) Telegram komutları (kısa uzun yoklama)
        try:
            updates = get_updates(token, offset, timeout=5)
        except Exception as e:
            log("getUpdates hatası: %s" % e)
            updates = []
        for upd in updates:
            offset = max(offset, int(upd.get("update_id", 0)) + 1)
            msg = upd.get("message") or {}
            chat = msg.get("chat") or {}
            text = (msg.get("text") or "").strip()
            if not text:
                continue
            if str(chat.get("id", "")) != str(chat_id):
                log("Yetkisiz sohbetten mesaj: %s" % chat.get("id"))
                continue
            cmd = text.split()[0].lower().split("@")[0]
            log("Komut: %s" % text)
            if cmd in ("/durum", "/status", "/start"):
                send_message(token, chat_id, build_summary(cards))
            elif cmd in ("/kartlar", "/cards"):
                send_message(token, chat_id, build_card_list(cards))
            elif cmd in ("/tara", "/scan"):
                send_message(token, chat_id, "🔍 Ağ taranıyor: %s.0/24 …" % prefix)
                found = scan_subnet(prefix, timeout=1.5)
                for ip, st in found.items():
                    update_card(ip, st, time.time())
                last_scan = time.time()
                send_message(token, chat_id, "Tarama bitti: %d kart yanıt verdi\n\n%s"
                             % (len(found), build_summary(cards)))
            elif cmd in ("/yardim", "/help", "/komutlar"):
                send_message(token, chat_id, build_help())
            else:
                send_message(token, chat_id, "Bilinmeyen komut. " + build_help())

        # 5) Bekleme (poll aralığı kadar; komutlar için en fazla 1 sn'lik dilimler)
        sleep_until = time.time() + args.poll
        while time.time() < sleep_until:
            time.sleep(min(1.0, max(0.0, sleep_until - time.time())))


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("\nDurduruldu.")
