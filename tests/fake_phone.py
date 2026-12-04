"""Plays the phone's side of the Wi-Fi link on this PC, to test MT5 PC Alarm for Windows without a phone.

    python tests/fake_phone.py --key <base64 link key> [--host 127.0.0.1] [--udp] [--no-pong] [--no-ack]
                               [--seconds 300] [--push-token T]

Then run a portable copy of the PC app next to a link.txt with the same key and
"--direct-peer 127.0.0.1:47823" (or --udp to answer its Wi-Fi search). Prints what arrives, with times.
"""
import argparse
import base64
import datetime
import json
import os
import socket
import sys
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import direct_reference as d  # noqa: E402


def ts():
    return datetime.datetime.now().strftime("%H:%M:%S.%f")[:-3]


def say(text):
    print(f"{ts()}  {text}", flush=True)


def serve(keys, sock, addr, pong, push_token, ack):
    try:
        if not d.phone_accept(keys, sock):
            say(f"REJECTED {addr}: wrong proof")
            sock.close()
            return
        say(f"LINKED from {addr[0]}:{addr[1]}")
        # Like the app: hello with its own Firebase address.
        d.send_frame(sock, keys.seal(json.dumps({"v": 1, "type": "hello", "app": "fake phone", "push": push_token})))
        while True:
            text = keys.open(d.read_frame(sock))
            if text is None:
                say("frame that doesn't open with this key")
                continue
            o = json.loads(text)
            if o.get("type") == "ping":
                say("ping" + (" (not answering)" if not pong else ""))
                if pong:
                    d.send_frame(sock, keys.seal(json.dumps({"v": 1, "type": "pong", "t": int(time.time() * 1000)})))
                continue
            lag = ""
            if o.get("sent"):
                lag = f" (sent {time.time() * 1000 - o['sent']:.0f} ms ago)"
            say(f"MESSAGE{lag} {text}")
            if ack and o.get("mid"):
                # Like the app: "got it", so the PC doesn't send it through Firebase too.
                d.send_frame(sock, keys.seal(json.dumps({"v": 1, "type": "ack", "mid": o["mid"]})))
    except Exception as e:
        say(f"link closed: {type(e).__name__} {e}")
    finally:
        sock.close()


def answer_search(keys, host):
    u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    u.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    u.bind((host, d.PORT))
    while True:
        data, addr = u.recvfrom(256)
        answer = d.answer_probe(keys, data, d.PORT)
        if answer:
            u.sendto(answer, addr)
            say(f"answered a search from {addr[0]}:{addr[1]}")
        else:
            say(f"ignored {len(data)} bytes from {addr[0]}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--key", required=True)
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--udp", action="store_true", help="also answer the PC's Wi-Fi search")
    ap.add_argument("--no-pong", action="store_true", help="never answer pings (the PC should give up after 50 s)")
    ap.add_argument("--no-ack", action="store_true", help="never confirm messages (the PC should use Firebase after 2 s)")
    ap.add_argument("--seconds", type=float, default=300)
    ap.add_argument("--push-token", default="", help="the Firebase address to tell the PC")
    args = ap.parse_args()
    keys = d.Keys(base64.b64decode(args.key))
    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((args.host, d.PORT))
    srv.listen(2)
    srv.settimeout(1)
    if args.udp:
        threading.Thread(target=answer_search, args=(keys, args.host), daemon=True).start()
    say(f"fake phone listening on {args.host}:{d.PORT}")
    end = time.time() + args.seconds
    while time.time() < end:
        try:
            sock, addr = srv.accept()
        except socket.timeout:
            continue
        threading.Thread(target=serve, args=(keys, sock, addr, not args.no_pong, args.push_token, not args.no_ack), daemon=True).start()
    say("fake phone done")


if __name__ == "__main__":
    main()
