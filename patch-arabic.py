#!/usr/bin/env python3
"""Full Arabic (values-ar) + RTL language option for ANME's app.
Usage: patch-arabic.py <nanomuse-full-root> <arabic-values-ar-dir>
Copies complete Arabic string resources, declares ar in locales_config,
adds Arabic to the in-app language picker, and arabizes the remaining
hardcoded user-visible Kotlin literals found by audit.
"""
import pathlib, shutil, sys

root = pathlib.Path(sys.argv[1])
src = pathlib.Path(sys.argv[2])
main = root / 'android/src/android/app/src/main'
res = main / 'res'

dest = res / 'values-ar'
dest.mkdir(parents=True, exist_ok=True)
for fn in ('strings.xml', 'nm_strings.xml'):
    shutil.copyfile(src / fn, dest / fn)
    print('arabic ->', dest / fn)

# Android Lint translation/RTL checks + pseudolocales (en-XA / ar-XB)
lint_src = src.parent / 'lint.xml'
if lint_src.exists():
    shutil.copyfile(lint_src, main.parent.parent / 'lint.xml')
    print('lint.xml ->', main.parent.parent / 'lint.xml')
gradle = main.parent.parent / 'build.gradle.kts'
g = gradle.read_text()
assert 'isPseudoLocalesEnabled' not in g
anchor = '    buildTypes {\n        release {'
assert anchor in g, 'buildTypes anchor missing'
g = g.replace(anchor, '    buildTypes {\n        debug {\n            isPseudoLocalesEnabled = true\n        }\n        release {', 1)
gradle.write_text(g)
print('pseudolocales enabled for debug')

# declare ar for per-app language settings
lc = res / 'xml/locales_config.xml'
s = lc.read_text()
assert 'android:name="ar"' not in s
s = s.replace('<locale android:name="en"/>',
              '<locale android:name="en"/>\n    <locale android:name="ar"/>', 1)
lc.write_text(s)
print('locales_config: ar added')

# in-app language picker: Arabic option (Jordan flag, self-name)
app = main / 'java/com/openminis/app/ui/settings/AppearanceScreen.kt'
s = app.read_text()
assert 'LanguageOption("ar"' not in s
anchor = '    LanguageOption("en", "\\uD83C\\uDDFA\\uD83C\\uDDF8", "English"),'
assert anchor in s, 'language picker anchor missing'
s = s.replace(anchor, anchor + '\n    LanguageOption("ar", "\\uD83C\\uDDEF\\uD83C\\uDDEA", "\\u0627\\u0644\\u0639\\u0631\\u0628\\u064A\\u0629"),', 1)
app.write_text(s)
print('language picker: ar added')

# Arabic is the default language on first run (ANME: full Arabic).
# Seed the saved-language pref once; the user can still change it in
# Settings -> Appearance -> Language (a saved choice is never overwritten).
main_act = main / 'java/com/openminis/app/MainActivity.kt'
s = main_act.read_text()
old = '        val code = getSharedPreferences(PREF_APPEARANCE, MODE_PRIVATE).getString(KEY_LANGUAGE, "") ?: ""'
assert old in s, 'applySavedLanguage anchor missing'
new = ('        val langPrefs = getSharedPreferences(PREF_APPEARANCE, MODE_PRIVATE)\n'
       '        if (!langPrefs.contains(KEY_LANGUAGE)) langPrefs.edit().putString(KEY_LANGUAGE, "ar").apply()\n'
       '        val code = langPrefs.getString(KEY_LANGUAGE, "ar") ?: "ar"')
s = s.replace(old, new, 1)
main_act.write_text(s)
print('default language: ar on first run')

# hardcoded user-visible literals (audit 2026-12-20): exact quoted-string
# replacement across Kotlin sources. Keys/ids/testTags are not in this map.
HARDCODED = {
    'Web Viewport': 'منفذ عرض الويب',
    'Default (auto by UA)': 'افتراضي (تلقائي حسب المتصفح)',
    'Custom': 'مخصص',
    'Set your own width × height': 'حدد العرض × الارتفاع بنفسك',
    'Width': 'العرض',
    'Height': 'الارتفاع',
    'Quick Set': 'إعداد سريع',
    'Remove': 'إزالة',
    'Read image': 'قراءة الصورة',
    'Browser screenshot': 'لقطة شاشة المتصفح',
    'Screen operation preview': 'معاينة عملية الشاشة',
    'Previous': 'السابق',
    'Next': 'التالي',
    'Show full summary': 'عرض الملخص الكامل',
    'Copy': 'نسخ',
    'Copy code': 'نسخ الكود',
    'Compact Summary': 'ملخص مضغوط',
    'Revert this compact?': 'التراجع عن هذا الضغط؟',
    'Attach': 'إرفاق',
    'Back': 'رجوع',
    'Cancel': 'إلغاء',
    'Category': 'الفئة',
    'Close': 'إغلاق',
    'Delete': 'حذف',
    'Edit Session': 'تعديل المحادثة',
    'Edit name': 'تعديل الاسم',
    'Image attachment': 'صورة مرفقة',
    'Live': 'مباشر',
    'Loading...': 'جارٍ التحميل...',
    'More': 'المزيد',
    'Move to…': 'نقل إلى…',
    'New Chat': 'محادثة جديدة',
    'Play video': 'تشغيل الفيديو',
    'Preview not available': 'المعاينة غير متاحة',
    'Reset': 'إعادة تعيين',
    'Save': 'حفظ',
    'Scroll to bottom': 'التمرير إلى الأسفل',
    'Scroll to previous message': 'التمرير إلى الرسالة السابقة',
    'Selected': 'محدد',
    'Send': 'إرسال',
    'Share': 'مشاركة',
    'Stop': 'إيقاف',
    'Title': 'العنوان',
    'Withdraw queued message': 'سحب الرسالة المنتظرة',
    'Deep Thinking': 'تفكير عميق',
    'Default Primary': 'الأساسي الافتراضي',
    'Default Sub': 'الفرعي الافتراضي',
    'Enter a name for the new model group.': 'أدخل اسماً لمجموعة النماذج الجديدة.',
    'Model no longer available': 'النموذج لم يعد متاحاً',
    'No models in this group.': 'لا نماذج في هذه المجموعة.',
    'Not connected': 'غير متصل',
    'Configured': 'مُعدّ',
    'Images API': 'واجهة الصور API',
    'Free': 'مجاني',
    'Auto': 'تلقائي',
    'Media': 'الوسائط',
    'Name saved': 'تم حفظ الاسم',
    'No app available to open this file.': 'لا يوجد تطبيق متاح لفتح هذا الملف.',
    'Invalid provider configuration file': 'ملف إعداد المزوّد غير صالح',
    'Failed to read file': 'تعذّرت قراءة الملف',
    'Calendar permission needed': 'يلزم إذن التقويم',
    'Contacts permission needed': 'يلزم إذن جهات الاتصال',
    'Location permission needed': 'يلزم إذن الموقع',
    'Microphone permission needed': 'يلزم إذن الميكروفون',
    'Notification access needed': 'يلزم الوصول إلى الإشعارات',
    'Notifications are off': 'الإشعارات متوقفة',
    'Photo location needed': 'يلزم موقع الصورة',
    'Photos permission needed': 'يلزم إذن الصور',
    'S3-Compatible Storage': 'تخزين متوافق مع S3',
    'SMB / Windows Share': 'مشاركة SMB / Windows',
    ' · Provider disabled': ' · المزوّد معطّل',
}
total = 0
for kt in (main / 'java').rglob('*.kt'):
    s = kt.read_text()
    orig = s
    for en, ar in HARDCODED.items():
        s = s.replace(f'"{en}"', f'"{ar}"')
    if s != orig:
        kt.write_text(s)
        total += 1
print(f'hardcoded literals arabized in {total} files')
print('ARABIC_PATCH_OK')
