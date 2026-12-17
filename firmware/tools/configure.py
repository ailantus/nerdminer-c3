#!/usr/bin/env python3
"""NerdMiner-C3 için seri port üzerinden hızlı yapılandırma.

Kullanım:
  python3 tools/configure.py --ssid EvWiFi --addr bc1q...
  python3 tools/configure.py --pool solo.ckpool.org --port 3333

WiFi şifresi sorulur (veya --password ile verilir). Her komut cihazı yeniden
başlattığı için script komutları sırayla, portu yeniden açarak gönderir.
"""
import argparse
import getpass
import sys
import time

import serial


def send_command(port: str, command: str, wait: float = 4.0) -> None:
    print(f">> {command.split('|')[0]}|..." if "|" in command else f">> {command}")
    with serial.Serial() as s:
        s.port = port
        s.baudrate = 115200
        s.timeout = 0.5
        s.dtr = False
        s.rts = False
        s.open()
        time.sleep(0.8)
        s.write((command + "\n").encode())
        s.flush()
        time.sleep(wait)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", default="/dev/ttyACM0")
    ap.add_argument("--ssid", help="WiFi ağ adı")
    ap.add_argument("--password", help="WiFi şifresi (verilmezse sorulur)")
    ap.add_argument("--addr", help="Bitcoin cüzdan adresi")
    ap.add_argument("--pool", help="Havuz sunucusu (ör. solo.ckpool.org)")
    ap.add_argument("--pool-port", type=int, default=3333)
    ap.add_argument("--pool-pass", default="x")
    args = ap.parse_args()

    if not (args.ssid or args.addr or args.pool):
        ap.error("en az bir ayar gerekli (--ssid, --addr veya --pool)")

    if args.ssid:
        pw = args.password if args.password is not None else getpass.getpass("WiFi şifresi: ")
        send_command(args.port, f"wifi {args.ssid}|{pw}")

    if args.addr:
        send_command(args.port, f"addr {args.addr}")

    if args.pool:
        send_command(args.port, f"pool {args.pool}|{args.pool_port}")
        send_command(args.port, f"pass {args.pool_pass}")

    print("Tamam. Ayar için: pio device monitor")
    return 0


if __name__ == "__main__":
    sys.exit(main())
