import subprocess, os, time, re, sys
PKG = "dev.anmeplak.agent"
OUT = "v43-video"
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

adb("install", "-r", "agent-computer-43-debug.apk", timeout=300)
# Arabic app locale (API 33+ per-app language), then launch
adb("shell", "cmd", "locale", "set-app-locales", PKG, "--locales", "ar")
print("app locales:", adb("shell", "cmd", "locale", "get-app-locales", PKG), flush=True)
# start screen recording in background on device
rec = subprocess.Popen(["adb", "shell", "screenrecord", "--time-limit", "120",
                        "--bit-rate", "6000000", "/sdcard/v43-arabic.mp4"])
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
adb("pull", "/sdcard/v43-arabic.mp4", f"{OUT}/v43-arabic.mp4", timeout=120)
print("video size:", os.path.getsize(f"{OUT}/v43-arabic.mp4") if os.path.exists(f"{OUT}/v43-arabic.mp4") else 0, flush=True)
print("done arabic=", arabic, "signin=", ok_signin, "ownkey=", ok_key, flush=True)
if not (arabic and ok_signin and ok_key):
    sys.exit(2)
