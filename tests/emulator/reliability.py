"""Does an alert from the PC ring the phone when Android is saving battery?

Runs on an Android emulator against a fake ntfy relay on this machine (the app is built with a throwaway
key and LINK_RELAY=http://10.0.2.2:8765/), so the real topic and the owner's phone are never involved.

Every case: put the phone in a hostile state (15%, battery saver, screen off, deep Doze, ...), send a
sealed alert the way the PC does, and time how long until the alarm sound is really playing.

The Wi-Fi link cases play the PC through `adb forward` (the protocol is in tests/direct_reference.py).
The Firebase cases send real Firebase messages (the owner's project; the throwaway link's topic, or this
emulator's own address, which the app tells the "PC" over the Wi-Fi link).
"""
import base64
import hashlib
import hmac
import json
import os
import re
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import direct_reference as dref  # noqa: E402

APP = "com.gahmed.mt5pcalarm"
TOPIC = os.environ["LINK_TOPIC"]
SECRET = base64.b64decode(os.environ["LINK_KEY"])
PORT = 8765
KEEPALIVE_S = 45  # what ntfy.sh really uses (measured 2026-11-22)

NEW_APK = "app/build/outputs/apk/debug/app-debug.apk"
out = Path("reliability-out")
out.mkdir(exist_ok=True)
results = []


# ---- the fake relay ---------------------------------------------------------------------------

class Relay:
    def __init__(self):
        self.lock = threading.Condition()
        self.messages = []
        self.streams = []
        self.requests = []
        self.hang_next_stream = False

    def publish(self, body):
        with self.lock:
            self.messages.append({
                "id": os.urandom(6).hex(), "time": int(time.time()), "event": "message",
                "topic": TOPIC, "message": body,
            })
            self.lock.notify_all()

    def live_streams(self):
        return [s for s in self.streams if s["alive"] and not s["silent"]]

    def silence_streams(self):
        """The connection looks open to the phone, but nothing will ever arrive on it again."""
        with self.lock:
            for s in self.streams:
                s["silent"] = True

    def close_streams(self):
        with self.lock:
            for s in self.streams:
                s["close"] = True
            self.lock.notify_all()


relay = Relay()


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def chunk(self, event):
        data = (json.dumps(event) + "\n").encode()
        self.wfile.write(b"%x\r\n%s\r\n" % (len(data), data))
        self.wfile.flush()

    def do_GET(self):
        url = urlparse(self.path)
        query = parse_qs(url.query)
        poll = query.get("poll", ["0"])[0] == "1"
        since = query.get("since", ["0"])[0]
        since = time.time() - int(since[:-1]) * 60 if since.endswith("m") else float(since)
        relay.requests.append((time.time(), "poll" if poll else "stream"))
        if not poll and relay.hang_next_stream:
            relay.hang_next_stream = False
            time.sleep(1500)  # accepted, never answered
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/x-ndjson")
        self.send_header("Transfer-Encoding", "chunked")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        me = {"alive": True, "silent": False, "close": False}
        try:
            if not poll:
                relay.streams.append(me)
                self.chunk({"id": os.urandom(4).hex(), "time": int(time.time()), "event": "open", "topic": TOPIC})
            sent = 0
            quiet_since = time.time()
            while True:
                with relay.lock:
                    if not poll and sent >= len(relay.messages) and not me["close"]:
                        relay.lock.wait(1)
                    new = relay.messages[sent:]
                    sent += len(new)
                if me["close"]:
                    break
                if me["silent"]:
                    time.sleep(1)
                    continue
                for m in new:
                    if m["time"] >= int(since):
                        self.chunk(m)
                        quiet_since = time.time()
                if poll:
                    break
                if time.time() - quiet_since >= KEEPALIVE_S:
                    self.chunk({"id": os.urandom(4).hex(), "time": int(time.time()), "event": "keepalive"})
                    quiet_since = time.time()
            self.wfile.write(b"0\r\n\r\n")
        except OSError:
            pass
        finally:
            me["alive"] = False


def seal(text):
    enc = hmac.new(SECRET, b"mt5pcalarm-enc", hashlib.sha256).digest()
    mac = hmac.new(SECRET, b"mt5pcalarm-mac", hashlib.sha256).digest()
    iv = os.urandom(16)
    ct = subprocess.run(
        ["openssl", "enc", "-aes-256-cbc", "-K", enc.hex(), "-iv", iv.hex()],
        input=text.encode(), capture_output=True, check=True,
    ).stdout
    body = iv + ct
    return "m1." + base64.b64encode(body + hmac.new(mac, body, hashlib.sha256).digest()).decode()


last_label = ""


def new_alert(label):
    """Every alert has its own text, so one case can't pass on the alarm of the case before it."""
    global last_label
    last_label = f"{label} #{os.urandom(3).hex()}"
    now = int(time.time() * 1000)
    return json.dumps({
        "v": 1, "type": "alerts", "sent": now, "mid": os.urandom(6).hex(),
        "alerts": [{"time": now, "terminal": "Emulator MT5", "source": "", "text": last_label}],
    })


def send_alert(label):
    relay.publish(seal(new_alert(label)))


# ---- the Wi-Fi link, playing the PC -----------------------------------------------------------

KEYS = dref.Keys(SECRET)


def wifi_connect(seconds=60):
    """Links to the phone like the PC does. Retries while the app isn't listening yet."""
    adb("forward", f"tcp:{dref.PORT}", f"tcp:{dref.PORT}")
    last = None
    end = time.time() + seconds
    while time.time() < end:
        try:
            return dref.pc_connect(KEYS, "127.0.0.1", dref.PORT, timeout=5)
        except Exception as e:
            last = e
            time.sleep(1)
    raise RuntimeError(f"couldn't link to the phone over the Wi-Fi port: {last}")


def wifi_read(sock, kind, seconds=10):
    """The next message of this type from the phone (skipping others, like its hello)."""
    end = time.time() + seconds
    while True:
        sock.settimeout(max(0.5, end - time.time()))
        text = KEYS.open(dref.read_frame(sock))
        if text is None:
            continue
        message = json.loads(text)
        if message.get("type") == kind:
            return message
        if time.time() > end:
            raise socket.timeout(f"no {kind}")


def wifi_ping(sock):
    """Pings like the PC; True if the phone answered with a sealed pong."""
    dref.send_frame(sock, seal(json.dumps({"v": 1, "type": "ping", "t": int(time.time() * 1000)})))
    try:
        wifi_read(sock, "pong")
        return True
    except (OSError, ValueError):
        return False


# ---- Firebase, playing the PC -----------------------------------------------------------------

FCM = json.loads(os.environ.get("FCM_SERVICE_ACCOUNT") or "null")
PUSH_TOPIC = "mt5pca-" + hmac.new(SECRET, b"mt5pcalarm-push", hashlib.sha256).digest()[:16].hex()
_fcm_token = {}


def fcm_access_token():
    if _fcm_token.get("until", 0) > time.time():
        return _fcm_token["token"]
    b64 = lambda b: base64.urlsafe_b64encode(b).rstrip(b"=")  # noqa: E731
    now = int(time.time())
    head = b64(json.dumps({"alg": "RS256", "typ": "JWT"}).encode())
    claims = b64(json.dumps({"iss": FCM["client_email"], "scope": "https://www.googleapis.com/auth/firebase.messaging",
                             "aud": "https://oauth2.googleapis.com/token", "iat": now, "exp": now + 3600}).encode())
    with tempfile.NamedTemporaryFile("w", suffix=".pem", delete=False) as f:
        f.write(FCM["private_key"])
        key_file = f.name
    try:
        sig = subprocess.run(["openssl", "dgst", "-sha256", "-sign", key_file], input=head + b"." + claims,
                             capture_output=True, check=True).stdout
    finally:
        os.remove(key_file)
    form = urllib.parse.urlencode({"grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer",
                                   "assertion": (head + b"." + claims + b"." + b64(sig)).decode()}).encode()
    answer = json.load(urllib.request.urlopen("https://oauth2.googleapis.com/token", form, timeout=20))
    _fcm_token.update(token=answer["access_token"], until=time.time() + 3000)
    return answer["access_token"]


def fcm_send(sealed, token=None):
    """Sends like the PC: high priority, to this phone's address or (without one) its topic."""
    target = {"token": token} if token else {"topic": PUSH_TOPIC}
    body = json.dumps({"message": {**target, "data": {"m": sealed},
                                   "android": {"priority": "HIGH", "ttl": "43200s"}}}).encode()
    request = urllib.request.Request(
        f"https://fcm.googleapis.com/v1/projects/{FCM['project_id']}/messages:send", body,
        {"Authorization": "Bearer " + fcm_access_token(), "Content-Type": "application/json"})
    try:
        urllib.request.urlopen(request, timeout=20).read()
        return True, "sent"
    except urllib.error.HTTPError as e:
        return False, f"HTTP {e.code} {e.read()[:200]!r}"


def phone_push_address(seconds=180):
    """The emulator's Firebase address, from the app's hello over the Wi-Fi link."""
    link = wifi_connect()
    try:
        end = time.time() + seconds
        while time.time() < end:
            try:
                hello = wifi_read(link, "hello", end - time.time())
            except (OSError, ValueError):
                return None
            if hello.get("push"):
                return hello["push"]
        return None
    finally:
        link.close()


def diary():
    return sh(f"cat /data/user_de/0/{APP}/shared_prefs/mt5_pc_alarm_diary.xml")


def expect_ring_by(name, limit, route, before):
    """expect_ring, and the app's log must say it came this way ([before] = how often it said so already)."""
    arrived = wait_for(alert_shown, limit, 0.25)
    if arrived is None:
        record(name, False, f"alert sent by {route} didn't arrive within {limit}s")
        return
    sounded = wait_for(alarm_sounding, 8, 0.5)
    if sounded is None:
        record(name, False, f"arrived after {arrived:.1f}s, but no alarm sound")
        return
    marker = f"Alert came by {route}"
    if wait_for(lambda: diary().count(marker) > before, 5) is None:
        record(name, False, f"rang after {arrived:.1f}s, but not by {route} (another way got there first)")
        return
    record(name, True, f"arrived after {arrived:.1f}s and sounded")


# ---- the phone --------------------------------------------------------------------------------

def adb(*args, timeout=90):
    try:
        done = subprocess.run(["adb", *args], capture_output=True, timeout=timeout)
        return (done.stdout + done.stderr).decode("utf-8", "replace")
    except subprocess.TimeoutExpired:
        return ""


def sh(command):
    return adb("shell", command)


def wait_for(condition, seconds, every=1.0):
    start = time.time()
    while time.time() - start < seconds:
        if condition():
            return time.time() - start
        time.sleep(every)
    return None


def alarm_sounding():
    return any(
        "state:started" in line and "USAGE_ALARM" in line
        for line in sh("dumpsys audio").splitlines()
    )


def alert_shown():
    return last_label in sh("dumpsys notification --noredact")


def as_root():
    adb("root")
    adb("wait-for-device")


def wait_boot():
    adb("wait-for-device", timeout=240)
    wait_for(lambda: sh("getprop sys.boot_completed").strip() == "1", 300, 3)
    as_root()
    sh("settings put global hide_error_dialogs 1")


def stop_alarm():
    sh(f"am broadcast -n {APP}/.StopAlarmReceiver")
    wait_for(lambda: not alarm_sounding(), 15)


def saving_battery(exempt=True, data_saver=False):
    sh(f"dumpsys deviceidle whitelist {'+' if exempt else '-'}{APP}")
    sh(f"cmd netpolicy set restrict-background {'true' if data_saver else 'false'}")
    sh("dumpsys battery unplug")
    sh("dumpsys battery set level 15")
    sh("settings put global low_power 1")
    sh("cmd power set-mode 1")
    sh("input keyevent KEYCODE_SLEEP")
    time.sleep(3)
    for _ in range(5):
        sh("dumpsys deviceidle force-idle deep")
        if sh("dumpsys deviceidle get deep").strip() == "IDLE":
            break
        time.sleep(3)
    saver = sh("settings get global low_power").strip()
    deep = sh("dumpsys deviceidle get deep").strip()
    print(f"      phone: saver={saver} doze={deep}", flush=True)
    if saver != "1" or deep != "IDLE":
        raise RuntimeError("the emulator didn't enter battery saver + deep Doze, so the test would prove nothing")


def relaxed():
    stop_alarm()
    sh("cmd connectivity set-package-networking-enabled true " + APP)
    sh("cmd connectivity set-chain3-enabled false")
    sh("dumpsys deviceidle unforce")
    sh("cmd power set-mode 0")
    sh("settings put global low_power 0")
    sh("dumpsys battery reset")
    sh("cmd netpolicy set restrict-background false")
    sh(f"dumpsys deviceidle whitelist +{APP}")
    sh("input keyevent KEYCODE_WAKEUP")
    sh("wm dismiss-keyguard")
    relay.hang_next_stream = False
    sh(f"am start -n {APP}/.MainActivity")
    time.sleep(2)
    sh("input keyevent KEYCODE_HOME")
    if wait_for(lambda: bool(relay.live_streams()), 100) is None:
        # A clean start, so one failure doesn't fail every case after it.
        sh(f"am force-stop {APP}")
        sh(f"am start -n {APP}/.MainActivity")
        time.sleep(3)
        sh("input keyevent KEYCODE_HOME")
        wait_for(lambda: bool(relay.live_streams()), 60)
    time.sleep(2)


def record(name, ok, detail):
    results.append((name, ok, detail))
    print(f"{'PASS' if ok else 'FAIL'}  {name}: {detail}", flush=True)
    if not ok:
        slug = re.sub(r"[^a-z0-9]+", "-", name.lower())
        (out / f"fail-{slug}.txt").write_text(
            "\n\n########\n".join([
                sh("dumpsys power"), sh("dumpsys netpolicy"), sh(f"dumpsys activity services {APP}"),
                sh(f"dumpsys alarm | grep -A8 {APP}"), sh("dumpsys audio"),
                sh(f"cat /data/user_de/0/{APP}/shared_prefs/mt5_pc_alarm_diary.xml"),
                adb("logcat", "-d", "-t", "8000"),
            ]),
            encoding="utf-8",
        )


def expect_ring(name, limit):
    arrived = wait_for(alert_shown, limit, 0.5)
    if arrived is None:
        record(name, False, f"alert didn't arrive within {limit}s")
        return
    sounded = wait_for(alarm_sounding, 8, 0.5)
    if sounded is None:
        record(name, False, f"arrived after {arrived:.1f}s, but no alarm sound")
        return
    record(name, True, f"arrived after {arrived:.1f}s and sounded")


def case_screen_on():
    relaxed()
    send_alert("screen on")
    expect_ring("control: screen on, battery full", 20)


def case_long_sleep():
    relaxed()
    saving_battery()
    time.sleep(240)
    send_alert("long sleep")
    expect_ring("after 4 min asleep in battery saver", 20)


def case_saver(name, exempt=True, data_saver=False):
    relaxed()
    saving_battery(exempt, data_saver)
    time.sleep(15)
    send_alert(name)
    expect_ring(name, 20)


def case_cpu_awake():
    relaxed()
    saving_battery()
    time.sleep(10)
    locks = [line.strip() for line in sh("dumpsys power").splitlines()
             if "PARTIAL_WAKE_LOCK" in line and "mt5pcalarm:" in line and "released" not in line]
    held = [line for line in locks if "DISABLED" not in line and "ACQ=" in line]
    record("CPU kept awake to hear the PC", bool(held), held[0] if held else "no active wake lock")


def case_silent_connection():
    relaxed()
    saving_battery()
    relay.silence_streams()
    send_alert("silent connection")
    expect_ring("connection went silent", 90)


def case_hung_connect():
    relaxed()
    saving_battery()
    relay.hang_next_stream = True
    relay.close_streams()
    time.sleep(8)
    if relay.hang_next_stream:
        print("      note: the app hadn't tried to reconnect yet", flush=True)
    send_alert("hung reconnect")
    expect_ring("reconnect got stuck", 90)


def case_killed():
    relaxed()
    saving_battery()
    sh(f"am stopservice -n {APP}/.LinkService")
    time.sleep(2)
    pid = sh(f"pidof {APP}").strip()
    if pid:
        sh(f"kill -9 {pid}")
    time.sleep(2)
    send_alert("killed")
    expect_ring("app killed in battery saver", 120)


def case_blocked():
    relaxed()
    saving_battery()
    sh("cmd connectivity set-chain3-enabled true")
    sh("cmd connectivity set-package-networking-enabled false " + APP)
    relay.silence_streams()
    time.sleep(100)
    send_alert("blocked")
    time.sleep(20)
    if alert_shown():
        record("internet cut off for 2 min, then back", False, "test error: the internet wasn't really cut off")
        return
    sh("cmd connectivity set-package-networking-enabled true " + APP)
    sh("cmd connectivity set-chain3-enabled false")
    expect_ring("internet cut off for 2 min, then back", 75)


def case_reboot():
    relaxed()
    adb("reboot")
    time.sleep(5)
    wait_boot()
    sh("dumpsys battery unplug")
    sh("dumpsys battery set level 15")
    sh("settings put global low_power 1")
    sh("input keyevent KEYCODE_SLEEP")
    send_alert("reboot")
    expect_ring("restarted on low battery, app never opened", 150)


def case_before_unlock():
    relaxed()
    sh("locksettings set-pin 1234")
    try:
        adb("reboot")
        time.sleep(5)
        wait_boot()
        sh("dumpsys battery unplug")
        sh("dumpsys battery set level 15")
        send_alert("before unlock")
        expect_ring("restarted with a PIN, not yet unlocked", 150)
    finally:
        sh("locksettings clear --old 1234")


def case_wifi(name, saver=True):
    """Only over the Wi-Fi link: the relay never gets this alert."""
    relaxed()
    link = wifi_connect()
    try:
        if saver:
            saving_battery()
            time.sleep(15)
        if not wifi_ping(link):
            record(name, False, "the phone didn't answer the ping")
            return
        before = diary().count("Alert came by Wi-Fi")
        dref.send_frame(link, seal(new_alert(name)))
        expect_ring_by(name, 10, "Wi-Fi", before)
    finally:
        link.close()


def case_wifi_and_relay_once():
    """The PC sends every message both ways; the phone must ring once."""
    name = "Wi-Fi + relay copy of one alert rings once"
    relaxed()
    link = wifi_connect()
    try:
        message = new_alert("both ways")
        dref.send_frame(link, seal(message))
        if wait_for(alarm_sounding, 10, 0.25) is None:
            record(name, False, "the Wi-Fi copy didn't ring")
            return
        stop_alarm()
        relay.publish(seal(message))  # same mid, different encryption, as the PC sends it
        again = wait_for(alarm_sounding, 20, 0.5)
        record(name, again is None, "rang once" if again is None else f"rang again {again:.1f}s after the relay copy")
    finally:
        link.close()


def case_wifi_wrong_key():
    name = "Wi-Fi: a PC without the key is refused"
    relaxed()
    wifi_connect().close()  # it is listening
    time.sleep(1)
    stranger = dref.Keys(os.urandom(32))
    sock = socket.create_connection(("127.0.0.1", dref.PORT), timeout=5)
    try:
        np_ = dref.read_exact(sock, 16)
        nc = os.urandom(16)
        sock.sendall(nc + stranger.proof(b"pc", np_, nc))
        try:
            dref.read_exact(sock, 32)
            record(name, False, "the phone answered a PC with the wrong key")
        except (OSError, ConnectionError):
            record(name, True, "the phone hung up")
    finally:
        sock.close()


def case_wifi_search():
    """The PC finds the phone with a broadcast; here it arrives through the emulator's UDP redirect."""
    name = "Wi-Fi: answers the PC's search"
    relaxed()
    redir = adb("emu", "redir", "add", f"udp:{dref.PORT}:{dref.PORT}")
    u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    u.settimeout(3)
    port = None
    try:
        for _ in range(5):
            nonce, probe = dref.probe(KEYS)
            u.sendto(probe, ("127.0.0.1", dref.PORT))
            try:
                data, _ = u.recvfrom(256)
            except socket.timeout:
                continue
            port = dref.parse_reply(KEYS, data, nonce)
            if port:
                break
    finally:
        u.close()
        adb("emu", "redir", "del", f"udp:{dref.PORT}")
    record(name, bool(port), f"answered with TCP port {port}" if port else f"no answer (redir: {redir.strip()[:80]})")


def case_firebase_topic():
    name = "Firebase to the topic, screen on"
    if not FCM:
        record(name, False, "test error: the FCM_SERVICE_ACCOUNT secret is missing")
        return
    relaxed()
    if wait_for(lambda: "Firebase backup ready" in diary(), 180, 5) is None:
        record(name, False, "the app never subscribed to its Firebase topic")
        return
    before = diary().count("Alert came by Firebase")
    ok, detail = fcm_send(seal(new_alert(name)))
    if not ok:
        record(name, False, f"test error: Firebase refused it: {detail}")
        return
    expect_ring_by(name, 90, "Firebase", before)


def case_firebase(name, kill=False):
    """Firebase only, to the phone's own address (as the PC sends once the Wi-Fi link told it)."""
    if not FCM:
        record(name, False, "test error: the FCM_SERVICE_ACCOUNT secret is missing")
        return
    relaxed()
    address = phone_push_address()
    if not address:
        record(name, False, "the app never said its Firebase address over the Wi-Fi link")
        return
    saving_battery()
    time.sleep(15)
    if kill:
        sh(f"am stopservice -n {APP}/.LinkService")
        time.sleep(2)
        pid = sh(f"pidof {APP}").strip()
        if pid:
            sh(f"kill -9 {pid}")
        time.sleep(2)
    before = diary().count("Alert came by Firebase")
    ok, detail = fcm_send(seal(new_alert(name)), token=address)
    if not ok:
        record(name, False, f"test error: Firebase refused it: {detail}")
        return
    expect_ring_by(name, 30, "Firebase", before)


def case_update():
    """Installed over 1.0.6, never opened: it must reconnect by itself and keep what it had saved."""
    send_alert("on the old version")
    before = last_label
    arrived = wait_for(alert_shown, 30) is not None
    stop_alarm()
    time.sleep(2)
    installing = time.time()
    installed = adb("install", "-r", NEW_APK, timeout=180)
    if "Success" not in installed:
        record("update from 1.0.6", False, "test error: couldn't install: " + installed[-200:])
        return
    if not arrived:
        record("update from 1.0.6", False, "test error: the old version didn't get its alert")
        return
    # Not live_streams(): the old version's connection looks open for a while after the update killed it.
    if wait_for(lambda: any(t > installing and kind == "stream" for t, kind in list(relay.requests)), 120) is None:
        record("update from 1.0.6", False, "didn't reconnect by itself")
        return
    kept = wait_for(lambda: before in sh(f"cat /data/user_de/0/{APP}/shared_prefs/mt5_pc_alarm.xml"), 20)
    if kept is None:
        record("update from 1.0.6", False, "the saved settings and alert list were lost")
        return
    if alert_shown():
        record("update from 1.0.6", False, "rang again for an alert it had already rung for")
        return
    send_alert("after the update")
    expect_ring("update from 1.0.6, not opened", 30)


def main():
    server = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    server.daemon_threads = True
    threading.Thread(target=server.serve_forever, daemon=True).start()

    wait_boot()
    sh(f"pm grant {APP} android.permission.POST_NOTIFICATIONS")
    sh(f"dumpsys deviceidle whitelist +{APP}")
    sh("cmd audio set-volume 4 5")
    sh(f"am start -n {APP}/.MainActivity")
    if wait_for(lambda: bool(relay.live_streams()), 90) is None:
        print("FAIL  the app never connected to the test relay", flush=True)
        (out / "never-connected.txt").write_text(adb("logcat", "-d", "-t", "3000"), encoding="utf-8")
        return 1

    cases = [
        case_update,
        case_screen_on,
        case_wifi_search,
        lambda: case_wifi("Wi-Fi link: screen on", saver=False),
        lambda: case_wifi("Wi-Fi link: 15%, battery saver, deep Doze"),
        case_wifi_and_relay_once,
        case_wifi_wrong_key,
        case_firebase_topic,
        lambda: case_firebase("Firebase only: 15%, battery saver, deep Doze"),
        lambda: case_firebase("Firebase only: app killed in battery saver", kill=True),
        lambda: case_saver("15%, battery saver, deep Doze"),
        lambda: case_saver("same, battery optimisation left on", exempt=False),
        lambda: case_saver("same, Data saver on too", exempt=True, data_saver=True),
        case_long_sleep,
        case_cpu_awake,
        case_silent_connection,
        case_hung_connect,
        case_killed,
        case_blocked,
        case_reboot,
        case_before_unlock,
    ]
    for case in cases:
        try:
            case()
        except Exception as e:
            record(getattr(case, "__name__", "case"), False, f"test error: {e}")

    print("\n==== summary", flush=True)
    for name, ok, detail in results:
        print(f"{'PASS' if ok else 'FAIL'}  {name}: {detail}", flush=True)
    print(f"{sum(ok for _, ok, _ in results)} of {len(results)} passed; "
          f"{sum(kind == 'poll' for _, kind in relay.requests)} polls, "
          f"{sum(kind == 'stream' for _, kind in relay.requests)} stream connections", flush=True)
    return 0 if all(ok for _, ok, _ in results) else 1


if __name__ == "__main__":
    sys.exit(main())
