#!/usr/bin/env python3
"""v42: black + wine-red logo design on the login/setup screens themselves.
Base is v30 behaviour (login present, no bypass, no seeded model).
Only colours + brand mark change; layout/shape untouched.
Usage: patch-v42.py <nanomuse-full-root> <logo-png>
"""
import pathlib, shutil, sys

root = pathlib.Path(sys.argv[1])
logo = pathlib.Path(sys.argv[2])
base = root / 'android/src/android/app/src/main/java'
res = root / 'android/src/android/app/src/main/res'

WINE = 'Color(0xFFC1122F)'       # wine red, replaces action blue on login screens
BLACK = 'Color.Black'
FILL = 'Color(0xFF1A1A1E)'       # dark card/disc fill
HAIR = 'Color(0xFF2E2E33)'
WHITE = 'Color.White'
MUTED = 'Color(0xFFB8B8BE)'

def patch(path, pairs, required=True):
    optional={'MuseTones.disc','MuseTones.hairline'}
    s = path.read_text()
    for old, new in pairs:
        n = s.count(old)
        if required and n == 0 and old not in optional:
            raise SystemExit(f'PATCH FAILED {path.name}: not found: {old!r}')
        s = s.replace(old, new)
        print(f'{path.name}: {old!r} x{n}')
    path.write_text(s)
    return s

# 1) logo drawable
dest = res / 'drawable-nodpi'
dest.mkdir(parents=True, exist_ok=True)
shutil.copyfile(logo, dest / 'anme_logo.png')
print('logo ->', dest / 'anme_logo.png')

# 2) brand mark: the new black/wine logo image instead of blue square + white N
brand = base / 'io/github/nanomuse/ui/muse/NmBrandMark.kt'
brand.write_text('''package io.github.nanomuse.ui.muse

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.openminis.app.R

/** v42: ANME's black/wine logo (red N crossed by the Akatsuki-style slash). */
@Composable
fun NmBrandMark(size: Dp = 104.dp, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.size(size).clip(RoundedCornerShape(size * 0.24f)).background(Color.Black),
    ) {
        Image(
            painter = painterResource(R.drawable.anme_logo),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
}
''')
print('NmBrandMark rewritten')

# 3) login/setup screens: black background, wine instead of blue, white text.
#    Shape/layout untouched (user: colours only).
common = [
    ('MuseTones.action', WINE),
    ('MuseTones.surface', BLACK),
    ('MuseTones.fill', FILL),
    ('MuseTones.disc', FILL),
    ('MuseTones.hairline', HAIR),
    ('MaterialTheme.colorScheme.onSurfaceVariant', MUTED),
    ('MaterialTheme.colorScheme.onSurface', WHITE),
    ('MaterialTheme.colorScheme.error', 'Color(0xFFFF6B6B)'),
    # text fields must stay readable on black
    ('focusedLabelColor = ' + WINE + ',',
     'focusedLabelColor = ' + WINE + ',\n'
     '                    focusedTextColor = Color.White,\n'
     '                    unfocusedTextColor = Color.White,\n'
     '                    unfocusedBorderColor = Color(0xFF3A3A40),\n'
     '                    unfocusedLabelColor = Color(0xFFB8B8BE),'),
]
# NOTE: indentation of inserted field colours varies; Kotlin does not care.

first = base / 'io/github/nanomuse/ui/onboarding/FirstRunSetup.kt'
s = patch(first, common)
assert 'MuseTones.' not in s, 'FirstRunSetup still uses MuseTones'
assert '0xFF0A66E4' not in s

cloud = base / 'io/github/nanomuse/ui/cloud/CloudSignInScreen.kt'
s = patch(cloud, common)
assert 'MuseTones.' not in s, 'CloudSignIn still uses MuseTones'
# back arrow + mode tab selected surface
s = cloud.read_text()
s = s.replace('Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.settings_back))',
              'Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.settings_back), tint = Color.White)')
# ModeTab: selected pill was surface(white in light) -> dark fill; text white/muted already via replacements
s = s.replace('.background(if (selected) Color.Black else Color.Transparent)',
              '.background(if (selected) Color(0xFF2A2A30) else Color.Transparent)')
cloud.write_text(s)
print('CloudSignIn back-arrow/mode-tab fixed')

# 4) model-selection screen (part of setup): force dark wine scheme around its Scaffold
model = base / 'com/openminis/app/ui/onboarding/OnboardingModelSelectionScreen.kt'
s = model.read_text()
assert 'darkColorScheme' not in s
s = s.replace('import androidx.compose.material3.MaterialTheme',
              'import androidx.compose.material3.MaterialTheme\nimport androidx.compose.material3.darkColorScheme\nimport androidx.compose.ui.graphics.Color')
old = '    Scaffold(\n        topBar = {'
assert old in s, 'model Scaffold anchor missing'
s = s.replace(old,
    '    MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFFC1122F), onPrimary = Color.White, '
    'background = Color.Black, surface = Color.Black, onSurface = Color.White, '
    'onSurfaceVariant = Color(0xFFB8B8BE), surfaceVariant = Color(0xFF1A1A1E))) {\n'
    '    Scaffold(\n        containerColor = Color.Black,\n        topBar = {', 1)
# close the MaterialTheme wrapper at end of the composable: file ends with the Scaffold lambda + }
tail = s.rstrip()
assert tail.endswith('}')
s = tail[:-1].rstrip() + '\n    }\n}\n'
model.write_text(s)
print('OnboardingModelSelection wrapped in black/wine scheme')

print('V42_PATCH_OK')

# --- fixes from emulator screenshots (v42 first run) ---
for f in (first, cloud):
    s = f.read_text()
    s = s.replace('unfocusedLabelColor = Color(0xFFB8B8BE),',
                  'unfocusedLabelColor = Color(0xFFB8B8BE),\n'
                  '                    disabledTextColor = Color(0xFF8A8A92),\n'
                  '                    disabledLabelColor = Color(0xFF8A8A92),\n'
                  '                    disabledBorderColor = Color(0xFF2A2A30),')
    s = s.replace('colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC1122F), contentColor = Color.White)',
                  'colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC1122F), contentColor = Color.White, '
                  'disabledContainerColor = Color(0xFF4A0A18), disabledContentColor = Color(0xFFB8B8BE))')
    f.write_text(s)
print('disabled colours fixed')

acct = base / 'io/github/nanomuse/ui/cloud/CloudAccountScreen.kt'
s = acct.read_text()
i = s.index('fun CommunityNoticeCard')
head, tail = s[:i], s[i:]
assert 'MuseCard(inset = inset) {' in tail
tail = tail.replace('MuseCard(inset = inset) {',
    'androidx.compose.material3.Surface(color = Color(0xFF1A1A1E), shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp), '
    'modifier = Modifier.fillMaxWidth().padding(horizontal = inset)) {', 1)
tail = tail.replace('tint = MuseTones.action', 'tint = Color(0xFFC1122F)')
tail = tail.replace('tint = MaterialTheme.colorScheme.onSurfaceVariant', 'tint = Color(0xFFB8B8BE)')
tail = tail.replace('color = MaterialTheme.colorScheme.onSurface,', 'color = Color(0xFFB8B8BE),')
tail = tail.replace('style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))',
                    'style = MaterialTheme.typography.titleSmall, color = Color.White, modifier = Modifier.weight(1f))')
acct.write_text(head + tail)
print('CommunityNoticeCard darkened')

chrome = base / 'io/github/nanomuse/ui/muse/MuseChrome.kt'
s = chrome.read_text()
assert '.background(MuseTones.surface)' in s
s = s.replace('.background(MuseTones.surface)', '.background(MaterialTheme.colorScheme.surfaceVariant)')
chrome.write_text(s)
comp = base / 'com/openminis/app/ui/settings/SettingsComponents.kt'
s = comp.read_text()
assert 'io.github.nanomuse.ui.home.MuseTones.surface' in s
s = s.replace('.background(io.github.nanomuse.ui.home.MuseTones.surface)',
              '.background(MaterialTheme.colorScheme.surfaceVariant)')
comp.write_text(s)
print('disc/settings-card follow scheme')

addp = base / 'com/openminis/app/ui/settings/AddProviderScreen.kt'
s = addp.read_text()
assert 'darkColorScheme' not in s
s = s.replace('import androidx.compose.material3.MaterialTheme',
              'import androidx.compose.material3.MaterialTheme\nimport androidx.compose.material3.darkColorScheme', 1)
assert '    when (step) {\n        AddProviderStep.CHOOSE_TYPE -> ChooseProviderScreen(' in s
s = s.replace('    when (step) {\n        AddProviderStep.CHOOSE_TYPE -> ChooseProviderScreen(',
    '    MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFFC1122F), onPrimary = Color.White, '
    'background = Color.Black, surface = Color.Black, onSurface = Color.White, '
    'onSurfaceVariant = Color(0xFFB8B8BE), surfaceVariant = Color(0xFF1A1A1E), '
    'outlineVariant = Color(0xFF2E2E33))) {\n    when (step) {\n        AddProviderStep.CHOOSE_TYPE -> ChooseProviderScreen(', 1)
anchor = '    }\n}\n\n/** Display order'
assert anchor in s
s = s.replace(anchor, '    }\n    }\n}\n\n/** Display order', 1)
addp.write_text(s)
print('AddProvider black/wine wrapper')
print('V42_FIXES_OK')

# sign-in back disc is white in light scheme: drop disc, white arrow on black
s = cloud.read_text()
assert 'MuseTopAppBar(' in s
s = s.replace('MuseTopAppBar(\n                title = {},', 'MuseTopAppBar(\n                disc = false,\n                title = {},', 1)
cloud.write_text(s)
print('sign-in disc off')
