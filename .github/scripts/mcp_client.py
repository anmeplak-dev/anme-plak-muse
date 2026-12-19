import subprocess, json, os, base64, sys, threading

env = dict(os.environ)
env["PATH"] = env["ANDROID_HOME"] + "/platform-tools:" + env["ANDROID_HOME"] + "/emulator:" + env["PATH"]
p = subprocess.Popen(["/tmp/adb-mcp"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=env)
_id = [0]
def send(obj):
    line = json.dumps(obj)
    print(">>", line[:300], flush=True)
    p.stdin.write(line + "\n"); p.stdin.flush()
def call(method, params=None):
    _id[0] += 1; my = _id[0]
    send({"jsonrpc": "2.0", "id": my, "method": method, "params": params or {}})
    while True:
        line = p.stdout.readline()
        if not line:
            err = p.stderr.read() if p.poll() is not None else ""
            raise RuntimeError(f"server closed waiting {method}: {err[:2000]}")
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except Exception:
            print("non-json:", line[:300]); continue
        if msg.get("id") == my:
            print("<<", json.dumps(msg)[:1500], flush=True)
            return msg
        print("notif/other:", json.dumps(msg)[:500], flush=True)

init = call("initialize", {"protocolVersion": "2024-11-05", "capabilities": {}, "clientInfo": {"name": "ci-test", "version": "1.0"}})
send({"jsonrpc": "2.0", "method": "notifications/initialized"})
tools_msg = call("tools/list")
tools = tools_msg.get("result", {}).get("tools", [])
with open("mcp-tools.json", "w") as f:
    json.dump(tools, f, indent=1)
print("TOOLS:", [t["name"] for t in tools])

def fill(tool, overrides):
    schema = tool.get("inputSchema") or {}
    props = schema.get("properties") or {}
    required = schema.get("required") or []
    args = {}
    for k in required:
        if k in overrides:
            args[k] = overrides[k]
        elif "serial" in k or "device" in k:
            args[k] = "emulator-5554"
        elif "path" in k or "file" in k or "output" in k:
            args[k] = "/tmp/mcp-screenshot.png"
        elif (props.get(k) or {}).get("type") in ("number", "integer"):
            args[k] = 100
        elif (props.get(k) or {}).get("type") == "boolean":
            args[k] = True
        else:
            args[k] = "emulator-5554"
    for k, v in overrides.items():
        if k in props:
            args[k] = v
    return args

def save_image(result, fname):
    for item in (result.get("content") or []):
        if item.get("type") == "image" and item.get("data"):
            with open(fname, "wb") as f:
                f.write(base64.b64decode(item["data"]))
            print("saved image", fname, os.path.getsize(fname))
            return True
    return False

results = {}
shot = next((t for t in tools if "screenshot" in t["name"]), None)
if shot:
    r = call("tools/call", {"name": shot["name"], "arguments": fill(shot, {})})
    results["screenshot1"] = r
    save_image(r.get("result") or {}, "mcp-screenshot.png")
tap_candidates = [t for t in tools if "tap" in t["name"]]
tap = None
for t in tap_candidates:
    props = ((t.get("inputSchema") or {}).get("properties") or {})
    if "x" in props and "y" in props:
        tap = t; break
if tap is None and tap_candidates:
    tap = tap_candidates[0]
if tap:
    r = call("tools/call", {"name": tap["name"], "arguments": fill(tap, {"x": 540, "y": 1200})})
    results["tap"] = r
if shot:
    import time; time.sleep(2)
    r = call("tools/call", {"name": shot["name"], "arguments": fill(shot, {})})
    results["screenshot2"] = r
    save_image(r.get("result") or {}, "mcp-screenshot-after-tap.png")
with open("mcp-result.json", "w") as f:
    json.dump(results, f, indent=1, default=str)
print("MCP_TEST_DONE shot=", shot["name"] if shot else None, "tap=", tap["name"] if tap else None)
p.terminate()
