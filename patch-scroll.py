#!/usr/bin/env python3
"""Lighten login/setup movement (ANME video 2026-12-20).

Causes found: welcome/sign-in content is taller than the screen in Arabic,
so it scrolls under a fixed footer/top bar (text clipped behind them), and
the whole Column is composed at once. Fix: compact hero/spacing so the
welcome page fits without scrolling on a tall phone, give the fixed footer
an opaque background + top padding so scrolling text never shows through
it, and trim the sign-in hero/spacing. Layout/shape otherwise untouched.
Usage: patch-scroll.py <nanomuse-full-root>
"""
import pathlib, sys

root = pathlib.Path(sys.argv[1])
base = root / 'android/src/android/app/src/main/java'

def patch(path, pairs):
    s = path.read_text()
    for old, new in pairs:
        n = s.count(old)
        if n == 0:
            raise SystemExit(f'PATCH FAILED {path.name}: not found: {old!r}')
        s = s.replace(old, new)
        print(f'{path.name}: {old!r} x{n}')
    path.write_text(s)

# Welcome/setup page: smaller hero + tighter rhythm so it fits one screen
first = base / 'io/github/nanomuse/ui/onboarding/FirstRunSetup.kt'
patch(first, [
    ('NmBrandMark(size = 104.dp)', 'NmBrandMark(size = 72.dp)'),
    ('Spacer(Modifier.height(12.dp))\n            hero()\n            Spacer(Modifier.height(20.dp))',
     'Spacer(Modifier.height(4.dp))\n            hero()\n            Spacer(Modifier.height(12.dp))'),
    ('Spacer(Modifier.height(24.dp))\n            content()\n            Spacer(Modifier.height(20.dp))',
     'Spacer(Modifier.height(14.dp))\n            content()\n            Spacer(Modifier.height(12.dp))'),
    # fixed footer: opaque background + top padding, scrolling text stops at it
    ('''        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 16.dp),''',
     '''        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.Black)
                .padding(horizontal = 24.dp)
                .padding(top = 10.dp, bottom = 16.dp),'''),
    # feature rows a touch tighter
    ('Spacer(Modifier.height(10.dp))\n        FeatureRow', 'Spacer(Modifier.height(8.dp))\n        FeatureRow'),
    ('Spacer(Modifier.height(18.dp))\n        NoticeCard', 'Spacer(Modifier.height(12.dp))\n        NoticeCard'),
])

# Sign-in: smaller hero + tighter top so form + Google button sit higher
cloud = base / 'io/github/nanomuse/ui/cloud/CloudSignInScreen.kt'
patch(cloud, [
    ('NmBrandMark(size = 64.dp)', 'NmBrandMark(size = 44.dp)'),
    ('Spacer(Modifier.height(12.dp))\n            // the app\'s icon',
     'Spacer(Modifier.height(4.dp))\n            // the app\'s icon'),
    ('Spacer(Modifier.height(18.dp))', 'Spacer(Modifier.height(10.dp))'),
])
# Splash/launcher mark: blue N -> wine on black (ANME video start screen)
res = root / 'android/src/android/app/src/main/res'
fg = res / 'drawable/ic_launcher_foreground_nm.xml'
s = fg.read_text()
assert '#FF015CFB' in s and '#FF0186FB' in s
fg.write_text(s.replace('#FF015CFB', '#FFC1122F').replace('#FF0186FB', '#FF7A0C1E'))
print('launcher foreground recoloured wine')
for rel in ('values/ic_launcher_background.xml', 'values-night/ic_launcher_background.xml'):
    p = res / rel
    if p.exists():
        t = p.read_text()
        import re
        t2 = re.sub(r'(<color name="ic_launcher_background">)#[0-9A-Fa-f]+(</color>)', r'\g<1>#FF000000\g<2>', t)
        p.write_text(t2)
        print(rel, 'background black')
# adaptive icons (day+night): exact approved logo image (black/wine, slash)
# as foreground; patch-v42 already copies it to drawable-nodpi/anme_logo.png
for rel in ('mipmap-anydpi-v26/ic_launcher.xml', 'mipmap-night-anydpi-v26/ic_launcher.xml'):
    icon = res / rel
    if icon.exists():
        icon.write_text('''<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/ic_launcher_background" />
    <foreground>
        <inset android:drawable="@drawable/anme_logo" android:inset="17%" />
    </foreground>
    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />
</adaptive-icon>
''')
        print(rel, '-> exact anme_logo')
# splash window: black background, wine mark (Android 12+ splash screen)
for rel in ('values/themes.xml', 'values-night/themes.xml'):
    p = res / rel
    t = p.read_text()
    t = t.replace('@android:color/white', '@android:color/black')
    if 'windowSplashScreenBackground' not in t:
        t = t.replace('</style>', '''        <item name="android:windowSplashScreenBackground">#FF000000</item>
        <item name="android:windowSplashScreenAnimatedIcon">@drawable/anme_logo</item>
        <item name="android:windowSplashScreenIconBackgroundColor">#FF000000</item>
    </style>''')
        p.write_text(t)
        print(rel, 'splash black/wine')
print('scroll patch OK')
