#!/usr/bin/env python3
"""Measure tracked authored programming-language bytes and nonblank lines.

Matches the baseline used for the Rust 20% roadmap: Kotlin Gradle scripts are
counted with Kotlin. XML, localization, configs, fixtures, binaries and external
dependencies are excluded. HTML includes its embedded JS/CSS. Git tracked
source only, not generated build products.
"""
from collections import defaultdict
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[2]
LANG = {".kt": "Kotlin", ".kts": "Kotlin", ".rs": "Rust", ".java": "Java",
        ".py": "Python", ".sh": "Shell", ".bat": "Batch", ".aidl": "AIDL", ".html": "HTML"}
rows = defaultdict(lambda: [0, 0, 0])
for name in subprocess.check_output(["git", "-C", str(ROOT), "ls-files", "-z"]).decode().split("\0"):
    if not name:
        continue
    path = ROOT / name
    language = "Shell" if name == "gradlew" else LANG.get(path.suffix)
    if language is None:
        continue
    data = path.read_bytes()
    row = rows[language]
    row[0] += 1
    row[1] += len(data)
    row[2] += sum(bool(line.strip()) for line in data.splitlines())
total = [sum(row[n] for row in rows.values()) for n in range(3)]
print("Language\tFiles\tBytes\tNonblank lines\tByte share\tLine share")
for name, (files, size, lines) in sorted(rows.items(), key=lambda entry: -entry[1][1]):
    print(f"{name}\t{files}\t{size}\t{lines}\t{size/total[1]*100:.3f}%\t{lines/total[2]*100:.3f}%")
print(f"TOTAL\t{total[0]}\t{total[1]}\t{total[2]}")
