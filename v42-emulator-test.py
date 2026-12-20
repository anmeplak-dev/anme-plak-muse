import subprocess, os, time, re, sys
PKG = "dev.anmeplak.agent"
OUT = "v42-shots"
os.makedirs(OUT, exist_ok=True)

def adb(*a, timeout=120):
    r = subprocess.run(["adb", *a], capture_output=True, text=True, timeout=timeout)
    print("adb", " ".join(a), "->", (r.stdout + r.stderr).strip()[:300], flush=True)
    return r.stdout

def shot(n):
    with open(f"{OUT}/{n}.png", "wb") as f:
        subprocess.run(["adb", "exec-out", "screencap", "-p"], stdout=f)
    print("shot", n, os.path.getsize(f"{OUT}/{n}.png"), flush=True)

def dump():
    adb("shell", "uiautomator", "dump", "/sdcard/window_dump.xml")
    return adb("shell", "cat", "/sdcard/window_dump.xml")

def tap_text(text, wait=3):
    xml = dump()
    m = re.search(r'text="' + re.escape(text) + r'"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)
    if not m:
        print("NOT FOUND:", text, flush=True)
        print(xml[:3000], flush=True)
        return False
    x = (int(m.group(1)) + int(m.group(3))) // 2
    y = (int(m.group(2)) + int(m.group(4))) // 2
    print(f"tap {text!r} at {x},{y}", flush=True)
    adb("shell", "input", "tap", str(x), str(y))
    time.sleep(wait)
    return True

adb("install", "-r", "agent-computer-42-debug.apk", timeout=300)
adb("shell", "monkey", "-p", PKG, "-c", "android.intent.category.LAUNCHER", "1")
for _ in range(20):
    time.sleep(3)
    if "Sign in" in dump(): break
shot("01-welcome")
xml = dump()
print("welcome has Sign in:", "Sign in" in xml, flush=True)
if tap_text("Sign in (free)"):
    shot("02-sign-in")
    adb("shell", "input", "keyevent", "4"); time.sleep(3)
    shot("03-back-welcome")
if tap_text("Use your own API key instead"):
    shot("04-own-key")
print("done", flush=True)
