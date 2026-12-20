import subprocess, os, time, re, sys
PKG = "dev.anmeplak.agent"
OUT = "v44-video"
os.makedirs(OUT, exist_ok=True)

def adb(*a, timeout=120):
    r = subprocess.run(["adb", *a], capture_output=True, text=True, timeout=timeout)
    print("adb", " ".join(a), "->", (r.stdout + r.stderr).strip()[:400], flush=True)
    return r.stdout

def shot(n):
    with open(f"{OUT}/{n}.png", "wb") as f:
        subprocess.run(["adb", "exec-out", "screencap", "-p"], stdout=f)
    print("shot", n, os.path.getsize(f"{OUT}/{n}.png"), flush=True)

def swipe_up_down(after_up, after_down):
    """Finger up (scroll content) then back down, shot after each direction.
    Caller takes the 'before' shot first. Ends back where it started, so the
    following tap_contains sees the original layout again."""
    adb("shell", "input", "swipe", "540", "1800", "540", "900", "600"); time.sleep(2)
    shot(after_up)
    adb("shell", "input", "swipe", "540", "900", "540", "1800", "600"); time.sleep(2)
    shot(after_down)

def dump():
    adb("shell", "uiautomator", "dump", "/sdcard/window_dump.xml")
    return adb("shell", "cat", "/sdcard/window_dump.xml")

def tap_contains(substr, wait=4):
    xml = dump()
    for m in re.finditer(r'text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
        if substr in m.group(1):
            x = (int(m.group(2)) + int(m.group(4))) // 2
            y = (int(m.group(3)) + int(m.group(5))) // 2
            print(f"tap {m.group(1)!r} at {x},{y}", flush=True)
            adb("shell", "input", "tap", str(x), str(y))
            time.sleep(wait)
            return True
    print("NOT FOUND containing:", substr, flush=True)
    print(xml[:4000], flush=True)
    return False

def mcp_check():
    """MCP gate after app launch: adb forward tcp:8766, read the token from
    the app files dir, then curl from the host: initialize, tools/list and
    tools/call ping with Bearer auth, plus a no-key request that must get
    401. Responses are saved in OUT; the token itself is never printed or
    saved. Returns True only if initialize succeeds, the ping tool exists,
    calling it succeeds, and the no-key request is rejected with 401."""
    import json
    adb("forward", "tcp:8766", "tcp:8766")
    token = ""
    for _ in range(15):  # token file may appear a few seconds after launch
        r = subprocess.run(["adb", "shell", "cat",
                            "/sdcard/Android/data/dev.anmeplak.agent/files/mcp-token.txt"],
                           capture_output=True, text=True, timeout=30)
        cand = r.stdout.strip()
        if cand and " " not in cand and "No such" not in cand:
            token = cand
            break
        time.sleep(2)
    print("MCP_TOKEN_FOUND:", bool(token), flush=True)
    if not token:
        return False

    def curl(path, payload, use_key=True, session=None):
        cmd = ["curl", "-sS", "-i", "-m", "15", "-w", "\n%{http_code}",
               "-H", "Content-Type: application/json",
               "-H", "Accept: application/json, text/event-stream"]
        if use_key:
            cmd += ["-H", f"Authorization: Bearer {token}"]
        if session:
            cmd += ["-H", f"Mcp-Session-Id: {session}"]
        cmd += ["-d", json.dumps(payload), f"http://127.0.0.1:8766{path}"]
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=30)
        body, _, code = r.stdout.rpartition("\n")
        m = re.search(r"(?im)^Mcp-Session-Id:\s*(\S+)", body)
        return (int(code) if code.strip().isdigit() else 0), body, (m.group(1) if m else session)

    def save(name, code, body):
        with open(f"{OUT}/{name}", "w") as f:
            f.write(f"HTTP {code}\n{body}\n")
        print("MCP", name, "HTTP", code, body[:300].replace("\n", " "), flush=True)

    init_payload = {"jsonrpc": "2.0", "id": 1, "method": "initialize",
                    "params": {"protocolVersion": "2025-03-26", "capabilities": {},
                               "clientInfo": {"name": "v44-emulator-check", "version": "0.44.0"}}}
    # streamable-HTTP endpoint is /mcp; fall back to / for a plain JSON-RPC
    # server. Retry while the server is still starting after launch.
    endpoint, code, body, session = None, 0, "", None
    for _ in range(8):
        for path in ("/mcp", "/"):
            code, body, session = curl(path, init_payload)
            if code == 200 and '"result"' in body:
                endpoint = path
                break
        if endpoint:
            break
        time.sleep(2)
    save("mcp-initialize.txt", code, body)
    print("MCP_ENDPOINT:", endpoint, flush=True)
    if not endpoint:
        print("MCP initialize FAILED", flush=True)
        return False
    code, body, session = curl(endpoint, {"jsonrpc": "2.0", "id": 2,
                               "method": "tools/list", "params": {}}, session=session)
    save("mcp-tools-list.txt", code, body)
    has_ping = code == 200 and re.search(r'"name"\s*:\s*"ping"', body) is not None
    print("MCP_PING_TOOL:", has_ping, flush=True)
    if not has_ping:
        return False
    code, body, session = curl(endpoint, {"jsonrpc": "2.0", "id": 3,
                               "method": "tools/call",
                               "params": {"name": "ping", "arguments": {}}}, session=session)
    save("mcp-tools-call-ping.txt", code, body)
    ping_ok = code == 200 and '"error"' not in body
    print("MCP_PING_CALL_OK:", ping_ok, flush=True)
    # channel gate: Muse posts, a connected model lists and replies text+image, Muse reads replies
    def call_tool(name, arguments, rid):
        return curl(endpoint, {"jsonrpc": "2.0", "id": rid, "method": "tools/call",
                               "params": {"name": name, "arguments": arguments}}, session=session)
    code, body, session = call_tool("channel_post", {"sender": "Muse", "text": "channel test: reply with text and image"}, 4)
    save("mcp-channel-post.txt", code, body)
    m = re.search(r'"id"\s*:\s*"([0-9a-f-]{36})"', body)
    message_id = m.group(1) if m else ""
    print("MCP_CHANNEL_POST:", code, bool(message_id), flush=True)
    code, body, session = call_tool("channel_list", {"limit": 5}, 5)
    save("mcp-channel-list.txt", code, body)
    channel_seen = code == 200 and message_id in body and "channel test" in body
    print("MCP_CHANNEL_SEEN:", channel_seen, flush=True)
    code, body, session = call_tool("channel_reply", {"messageId": message_id, "sender": "model-test", "text": "text reply ok"}, 6)
    save("mcp-channel-reply-text.txt", code, body)
    tiny_png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8Xw8AAwMCAO+ip1sAAAAASUVORK5CYII="
    code, body, session = call_tool("channel_reply", {"messageId": message_id, "sender": "model-test", "imageBase64": tiny_png, "imageMimeType": "image/png"}, 7)
    save("mcp-channel-reply-image.txt", code, body)
    code, body, session = call_tool("channel_replies", {"messageId": message_id}, 8)
    save("mcp-channel-replies.txt", code, body)
    channel_ok = channel_seen and code == 200 and "text reply ok" in body and "image" in body
    print("MCP_CHANNEL_OK:", channel_ok, flush=True)
    nokey_code, body, _ = curl(endpoint, init_payload, use_key=False)
    save("mcp-no-key.txt", nokey_code, body)
    print("MCP_NO_KEY_401:", nokey_code == 401, flush=True)
    adb("forward", "--remove", "tcp:8766")
    return ping_ok and channel_ok and nokey_code == 401

adb("install", "-r", "agent-computer-44-debug.apk", timeout=300)
# Arabic app locale (API 33+ per-app language), then launch
adb("shell", "cmd", "locale", "set-app-locales", PKG, "--locales", "ar")
print("app locales:", adb("shell", "cmd", "locale", "get-app-locales", PKG), flush=True)
# start screen recording in background on device
rec = subprocess.Popen(["adb", "shell", "screenrecord", "--time-limit", "120",
                        "--bit-rate", "6000000", "/sdcard/v44-arabic.mp4"])
time.sleep(2)
adb("shell", "monkey", "-p", PKG, "-c", "android.intent.category.LAUNCHER", "1")
arabic = False
for _ in range(25):
    time.sleep(3)
    xml = dump()
    if "مرحباً بك" in xml or "تسجيل الدخول" in xml:
        arabic = True
        break
print("ARABIC_ON_SCREEN:", arabic, flush=True)
# MCP gate right after launch (app confirmed up); failure fails the run
# via exit(2) at the end, after the video/screenshots are still collected
mcp_ok = mcp_check()
print("MCP_OK:", mcp_ok, flush=True)
time.sleep(3)
shot("01-welcome-ar")  # before swipe
# swipe up then back down on the welcome screen, shot after each direction
swipe_up_down("02-welcome-scroll-ar", "02b-welcome-after-swipe-down-ar")
ok_signin = tap_contains("تسجيل الدخول")
if ok_signin:
    shot("03-sign-in-ar")  # before swipe
    # same up/down swipe on the sign-in screen, shot after each direction;
    # ends back at the original layout before the Google tap below
    swipe_up_down("03a-sign-in-after-swipe-up-ar", "03a2-sign-in-after-swipe-down-ar")
    time.sleep(2)
    if tap_contains("المتابعة بحساب Google"):
        shot("03b-google-picker")
        time.sleep(2)
        adb("shell", "input", "keyevent", "4"); time.sleep(3)
        shot("03c-back-sign-in-ar")
    adb("shell", "input", "keyevent", "4"); time.sleep(3)
    shot("04-back-welcome-ar")
ok_key = tap_contains("API")
if ok_key:
    shot("05-own-key-ar")
    time.sleep(3)
# session persistence check: close the app fully and reopen it
adb("shell", "am", "force-stop", PKG); time.sleep(2)
adb("shell", "monkey", "-p", PKG, "-c", "android.intent.category.LAUNCHER", "1")
time.sleep(6)
xml = dump()
print("REOPEN_WELCOME_AR:", "مرحباً بك" in xml, "REOPEN_GOOGLE_OR_HOME:", ("تسجيل الدخول" in xml), flush=True)
shot("06-reopen-ar")
time.sleep(2)
# stop recording
adb("shell", "pkill", "-INT", "screenrecord")
try:
    rec.wait(timeout=30)
except Exception:
    rec.kill()
time.sleep(2)
adb("pull", "/sdcard/v44-arabic.mp4", f"{OUT}/v44-arabic.mp4", timeout=120)
print("video size:", os.path.getsize(f"{OUT}/v44-arabic.mp4") if os.path.exists(f"{OUT}/v44-arabic.mp4") else 0, flush=True)
print("done arabic=", arabic, "signin=", ok_signin, "ownkey=", ok_key, "mcp=", mcp_ok, flush=True)
if not (arabic and ok_signin and ok_key and mcp_ok):
    sys.exit(2)
