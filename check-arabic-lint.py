#!/usr/bin/env python3
"""Fail if Android Lint reports translation problems in values-ar."""
import pathlib, sys, xml.etree.ElementTree as ET
reports = list(pathlib.Path("nanomuse-full/android/src/android/app/build/reports").glob("lint-results-debug.xml"))
if not reports:
    print("NO LINT REPORT FOUND"); sys.exit(1)
root = ET.parse(reports[0]).getroot()
ar_issues, total = [], 0
for issue in root.iter("issue"):
    total += 1
    locs = [l.get("file", "") for l in issue.iter("location")]
    if issue.get("id") in ("MissingTranslation","ExtraTranslation","MissingQuantity","ImpliedQuantity","StringFormatMatches","StringFormatCount","Untranslatable") and any("values-ar" in f for f in locs):
        ar_issues.append((issue.get("id"), issue.get("message"), locs))
print(f"lint issues total={total} values-ar={len(ar_issues)}")
for i in ar_issues[:50]:
    print("AR-LINT", i)
sys.exit(1 if ar_issues else 0)
