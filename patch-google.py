#!/usr/bin/env python3
"""One-tap Google account channel on the sign-in screen (ANME, 2026-12-20).

A single button opens the system Google account picker
(AccountManager.newChooseAccountIntent, no Google Cloud client ID needed
because we only read the chosen account's e-mail address, we do not get a
Google token). The chosen e-mail fills the identifier field and the
existing sign-in code is requested automatically, so account creation and
returning sign-in both continue through the current relay flow (whose
models include the current DeepSeek provider). Choosing a Google account
alone does not grant DeepSeek; the code step is what signs in.
Usage: patch-google.py <nanomuse-full-root>
"""
import pathlib, sys

root = pathlib.Path(sys.argv[1])
main = root / 'android/src/android/app/src/main'
screen = main / 'java/io/github/nanomuse/ui/cloud/CloudSignInScreen.kt'
s = screen.read_text()

# imports
s = s.replace('import android.content.Intent',
              'import android.accounts.AccountManager\nimport android.app.Activity\nimport android.content.Intent', 1)
s = s.replace('import androidx.compose.runtime.Composable',
              'import androidx.activity.compose.rememberLauncherForActivityResult\n'
              'import androidx.activity.result.contract.ActivityResultContracts\n'
              'import androidx.compose.runtime.Composable', 1)

# sendCode takes an explicit target so the picker result can request the
# code immediately without waiting for state recomposition.
old = '''    fun sendCode() {
        if (sending || identifier.isBlank() || phoneAbroad) return
        error = null
        sending = true
        scope.launch {
            try {
                NanoMuseCloud.requestCode(context, identifier)'''
new = '''    fun sendCode(target: String = identifier) {
        if (sending || target.isBlank() || SignInIdentifier.phoneOutsideMainland(target)) return
        error = null
        sending = true
        scope.launch {
            try {
                NanoMuseCloud.requestCode(context, target)'''
assert old in s, 'sendCode anchor missing'
s = s.replace(old, new, 1)

# account picker launcher, declared after sendCode/verify/login helpers:
# anchor on canSubmit
anchor = '    val canSubmit = when {'
assert anchor in s
launcher = '''    // One tap: pick a Google account already on the phone, fill the
    // e-mail, and request the sign-in code right away. No client ID and
    // no Google token: only the account name (the e-mail) comes back.
    val googlePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val email = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
            if (!email.isNullOrBlank()) {
                identifier = email
                byPassword = false
                codeSent = false
                code = ""
                sendCode(email)
            }
        }
    }

'''
s = s.replace(anchor, launcher + anchor, 1)

# the button, above the code/password switch
anchor2 = '            // Two ways in: a code to the address, or the password set under Account.'
assert anchor2 in s
button = '''            // Fast channel: one tap on a Google account already on this
            // phone fills the e-mail and sends the code by itself. Works
            // for a new account and for signing back in.
            Button(
                onClick = {
                    val intent = AccountManager.newChooseAccountIntent(
                        null, null, arrayOf("com.google"), null, null, null, null,
                    )
                    runCatching { googlePicker.launch(intent) }
                        .onFailure { error = context.getString(R.string.nm_google_unavailable) }
                },
                enabled = !sending && !verifying,
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                modifier = Modifier.fillMaxWidth().height(50.dp),
            ) {
                Text(
                    text = stringResource(R.string.nm_google_continue),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.nm_google_hint),
                fontSize = 12.sp,
                lineHeight = 16.sp,
                color = muted,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(16.dp))

'''
s = s.replace(anchor2, button + anchor2, 1)
screen.write_text(s)
print('CloudSignInScreen: Google one-tap button')

# strings: English in values, Arabic in values-ar (copied earlier by patch-arabic)
en = main / 'res/values/nm_strings.xml'
t = en.read_text()
assert 'nm_google_continue' not in t
t = t.replace('</resources>',
              '    <string name="nm_google_continue">Continue with Google</string>\n'
              '    <string name="nm_google_hint">Pick a Google account on this phone and we fill your e-mail and send the sign-in code automatically.</string>\n'
              '    <string name="nm_google_unavailable">No Google account picker is available on this phone. Type your e-mail instead.</string>\n'
              '</resources>', 1)
en.write_text(t)
ar = main / 'res/values-ar/nm_strings.xml'
t = ar.read_text()
assert 'nm_google_continue' not in t
t = t.replace('</resources>',
              '    <string name="nm_google_continue">المتابعة بحساب Google</string>\n'
              '    <string name="nm_google_hint">اختر حساب Google الموجود على هاتفك، ونعبّئ بريدك ونرسل كود الدخول تلقائياً.</string>\n'
              '    <string name="nm_google_unavailable">لا يوجد منتقي حسابات Google على هذا الهاتف. اكتب بريدك بدلاً من ذلك.</string>\n'
              '</resources>', 1)
ar.write_text(t)
print('strings en+ar added')
print('GOOGLE_PATCH_OK')
