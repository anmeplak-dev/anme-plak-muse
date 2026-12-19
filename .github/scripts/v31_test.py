import subprocess, json, os, base64, time, re, xml.etree.ElementTree as ET

PKG = "dev.anmeplak.agent"
OUT = "v31-proof"
os.makedirs(OUT, exist_ok=True)
report = {"package": PKG, "taps": [], "notes": []}

def adb(*args, timeout=60):
    r = subprocess.run(["adb", *args], capture_output=True, text=True, timeout=timeout)
    return (r.stdout or "") + (r.stderr or "")

def foreground():
    out = adb("shell", "dumpsys", "window", "windows")
    m = re.findall(r"mCurrentFocus=Window\{[^}]*\s([\w.]+)/([\w.$]+)\}", out)
    if m:
        return "/".join(m[0])
    out2 = adb("shell", "dumpsys", "activity", "activities")
    m2 = re.findall(r"topResumedActivity=ActivityRecord\{[^}]*\s([\w.]+)/([\w.$]+)", out2)
    return "/".join(m2[0]) if m2 else "unknown"

def launch():
    adb("shell", "monkey", "-p", PKG, "-c", "android.intent.category.LAUNCHER", "1")
    time.sleep(6)

# --- MCP client ---
env = dict(os.environ)
env["PATH"] = env.get("ANDROID_HOME", "") + "/platform-tools:" + env.get("ANDROID_HOME", "") + "/emulator:" + env["PATH"]
p = subprocess.Popen(["/tmp/adb-mcp"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                     stderr=subprocess.PIPE, text=True, env=env)
_id = [0]
def send(obj):
    p.stdin.write(json.dumps(obj) + "\n"); p.stdin.flush()
def call(method, params=None):
    _id[0] += 1; my = _id[0]
    send({"jsonrpc": "2.0", "id": my, "method": method, "params": params or {}})
    while True:
        line = p.stdout.readline()
        if not line:
            raise RuntimeError(f"MCP closed waiting {method}")
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except Exception:
            continue
        if msg.get("id") == my:
            return msg

call("initialize", {"protocolVersion": "2024-11-05", "capabilities": {},
                    "clientInfo": {"name": "v31-test", "version": "1.0"}})
send({"jsonrpc": "2.0", "method": "notifications/initialized"})
tools = call("tools/list").get("result", {}).get("tools", [])
toolmap = {t["name"]: t for t in tools}
report["mcp_tools"] = len(tools)
print("MCP tools:", len(tools), sorted(toolmap)[:20], flush=True)

def mcp(name, args=None):
    if name not in toolmap:
        report["notes"].append(f"tool missing: {name}")
        return {}
    props = ((toolmap[name].get("inputSchema") or {}).get("properties") or {})
    a = {k: v for k, v in (args or {}).items() if k in props}
    r = call("tools/call", {"name": name, "arguments": a})
    return r.get("result") or {}

def mcp_text(result):
    return "\n".join(i.get("text", "") for i in (result.get("content") or []) if i.get("type") == "text")

def shot(fname):
    r = mcp("screenshot", {"serial": "emulator-5554"})
    for item in (r.get("content") or []):
        if item.get("type") == "image" and item.get("data"):
            with open(os.path.join(OUT, fname), "wb") as f:
                f.write(base64.b64decode(item["data"]))
            print("shot", fname, flush=True)
            return True
    # fallback raw adb
    with open(os.path.join(OUT, fname), "wb") as f:
        subprocess.run(["adb", "exec-out", "screencap", "-p"], stdout=f)
    report["notes"].append(f"screenshot fallback adb: {fname}")
    return os.path.getsize(os.path.join(OUT, fname)) > 0

def ui_dump():
    out = adb("exec-out", "uiautomator", "dump", "/dev/tty")
    i = out.find("<?xml")
    if i < 0:
        return None, out[:2000]
    return out[i:], ""

def clickables(xml):
    els = []
    if not xml:
        return els
    try:
        root = ET.fromstring(xml)
    except Exception as e:
        report["notes"].append(f"xml parse: {e}")
        return els
    for n in root.iter("node"):
        if n.get("clickable") != "true":
            continue
        m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds", ""))
        if not m:
            continue
        x1, y1, x2, y2 = map(int, m.groups())
        if x2 - x1 < 20 or y2 - y1 < 20:
            continue
        label = (n.get("text") or n.get("content-desc") or n.get("resource-id") or "").strip()
        els.append({"label": label[:80], "x": (x1 + x2) // 2, "y": (y1 + y2) // 2,
                    "bounds": [x1, y1, x2, y2], "class": n.get("class", "")})
    return els

def visible_texts(xml):
    if not xml:
        return []
    try:
        root = ET.fromstring(xml)
    except Exception:
        return []
    texts = []
    for n in root.iter("node"):
        t = (n.get("text") or n.get("content-desc") or "").strip()
        if t and t not in texts:
            texts.append(t[:100])
    return texts[:40]

# --- install already done by workflow; launch ---
report["installed"] = PKG in adb("shell", "pm", "list", "packages", PKG)
adb("logcat", "-c")
rec = subprocess.Popen(["adb","shell","screenrecord","--time-limit","170","/sdcard/v31-test.mp4"])
time.sleep(1)
launch()
report["foreground_after_launch"] = foreground()
report["pid"] = adb("shell", "pidof", PKG).strip()
shot("01-launch.png")
xml, err = ui_dump()
report["launch_texts"] = visible_texts(xml)
d = mcp("describe_ui", {"serial": "emulator-5554"})
with open(os.path.join(OUT, "describe-ui-launch.txt"), "w") as f:
    f.write(mcp_text(d))

# permission dialog handling
for _ in range(3):
    xml, _ = ui_dump()
    els = clickables(xml)
    allow = next((e for e in els if re.search(r"allow|while using|only this time|سماح", e["label"], re.I)), None)
    if not allow:
        break
    mcp("tap", {"x": allow["x"], "y": allow["y"], "serial": "emulator-5554"})
    report["notes"].append(f"tapped permission: {allow['label']}")
    time.sleep(2)
shot("02-after-permissions.png")

# --- tap buttons like a user ---
xml, _ = ui_dump()
els = clickables(xml)
size = adb("shell", "wm", "size")
m = re.search(r"(\d+)x(\d+)", size)
W, H = (int(m.group(1)), int(m.group(2))) if m else (1080, 1920)
report["screen"] = [W, H]
els = [e for e in els if e["y"] < H * 0.93 and e["y"] > 40]
seen, uniq = set(), []
for e in sorted(els, key=lambda e: (e["y"], e["x"])):
    key = (e["label"], e["x"] // 60, e["y"] // 60)
    if key in seen:
        continue
    seen.add(key); uniq.append(e)
report["clickables_found"] = uniq[:30]
print("clickables:", json.dumps(uniq[:15], ensure_ascii=False), flush=True)

for i, e in enumerate(uniq[:8], 1):
    if PKG not in foreground():
        launch()
    before = foreground()
    r = mcp("tap", {"x": e["x"], "y": e["y"], "serial": "emulator-5554"})
    time.sleep(3)
    after = foreground()
    xml2, _ = ui_dump()
    fname = f"tap{i:02d}.png"
    shot(fname)
    entry = {"n": i, "label": e["label"], "x": e["x"], "y": e["y"],
             "before": before, "after": after,
             "texts_after": visible_texts(xml2)[:15],
             "mcp_reply": mcp_text(r)[:300], "screenshot": fname}
    report["taps"].append(entry)
    print("TAP", json.dumps(entry, ensure_ascii=False)[:600], flush=True)
    # back to home screen of app
    mcp("press_key", {"key": "back", "serial": "emulator-5554"})
    time.sleep(2)
    if PKG not in foreground():
        launch()

shot("99-final.png")
try:
    rec.terminate()
except Exception:
    pass
time.sleep(3)
adb("pull","/sdcard/v31-test.mp4",os.path.join(OUT,"v31-test.mp4"))
report["video_bytes"]=os.path.getsize(os.path.join(OUT,"v31-test.mp4")) if os.path.exists(os.path.join(OUT,"v31-test.mp4")) else 0
report["foreground_final"] = foreground()
report["pid_final"] = adb("shell", "pidof", PKG).strip()
log = adb("logcat", "-d", "-t", "800")
with open(os.path.join(OUT, "logcat.txt"), "w") as f:
    f.write(log)
report["crashes"] = [ln[:300] for ln in log.splitlines()
                     if "FATAL EXCEPTION" in ln or ("AndroidRuntime" in ln and PKG in ln)][:10]
with open(os.path.join(OUT, "report.json"), "w") as f:
    json.dump(report, f, ensure_ascii=False, indent=1)
print("V31_TEST_DONE", json.dumps({k: report[k] for k in
      ["installed", "foreground_after_launch", "pid", "foreground_final", "crashes"]},
      ensure_ascii=False), flush=True)
p.terminate()
