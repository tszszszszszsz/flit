#!/usr/bin/env python3
"""Deterministic pre-commit checks for the Flit tree.

Complements scripts/check-test-xml.py. This tool checks claims that have
repeatedly drifted in this project: counts quoted as current, assembly and
signing statements, advertised versions, forbidden narration, and evidence
records that are referenced but absent.

It is read-only and uses only the Python standard library. It does not run
Gradle, git, or any network operation.

Exit 0 when every check passes; 1 otherwise.
"""

from __future__ import annotations

import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

DOC_FILES = [
    "README.md",
    "RELEASE_NOTES.md",
    "docs/STATUS.md",
    "docs/TESTING.md",
    "docs/SECURITY.md",
    "docs/FAILURE-MODES.md",
    "docs/CONTRACTS.md",
    "docs/OPERATIONS.md",
    "docs/QUALITY-CONFIDENCE.md",
    "docs/PRODUCT-DECISIONS.md",
    "docs/PERFORMANCE.md",
    ".github/workflows/rig.yml",
]

CURRENT_COUNT = 1539
HISTORICAL = ("778", "769", "714", "588", "302", "356", "519")
STALE_CLAIMS = [
    "no green claim is made",
    "no green claim is made here",
    "not recorded here",
    "no green result is recorded",
    "has not produced a result",
    "still in the background",
    "pending rerun",
    "assembly rerun is still pending",
    "release release",
    "no PURE gate test",
    "no trusted-senders gate",
    "X-Panic-Cert",
]
FORBIDDEN = [
    r"\buser decided\b",
    r"\bAI decided\b",
    r"\bI decided\b",
    r"\bwe decided\b",
    r"\bhonest\b",
    r"\bno-fluff\b",
    r"\b(is|are|this is|constitutes|establishes) a security proof\b(?<![\w\s]none)(?<![\w\s]not)",
]

REQUIRED_FILES = [
    "docs/STATUS.md",
    "docs/roadmap/failure-analysis.md",
    "scripts/check-test-xml.py",
]


def read(path: str) -> str:
    p = ROOT / path
    return p.read_text(encoding="utf-8") if p.exists() else ""


def line_of(text: str, needle: str) -> int | None:
    for i, line in enumerate(text.splitlines(), 1):
        if needle.lower() in line.lower():
            return i
    return None


def check(cond: bool, message: str, failures: list[str]) -> None:
    if not cond:
        failures.append(message)


def main() -> int:
    failures: list[str] = []
    docs = {p: read(p) for p in DOC_FILES}
    blob = "\n".join(docs.values())

    # 1. Required records survive a clean checkout.
    for path in REQUIRED_FILES:
        check((ROOT / path).exists(), f"missing required record: {path}", failures)

    # 2. No stale "pending / no green" wording, including lowercase variants.
    for path, text in docs.items():
        for claim in STALE_CLAIMS:
            n = line_of(text, claim)
            if n is not None:
                failures.append(f"{path}:{n}: stale claim {claim!r}")

    # 3. No forbidden narration or slogan wording.
    for path, text in docs.items():
        for pattern in FORBIDDEN:
            for m in re.finditer(pattern, text, re.IGNORECASE):
                n = text.count("\n", 0, m.start()) + 1
                line = text.splitlines()[n - 1].lower()
                if re.search(r"\bnone\b|\bnot\b|\bno\b", line):
                    continue
                failures.append(f"{path}:{n}: forbidden wording {m.group(0)!r}")

    # 4. Version identity: one declared version, historical mentions labelled.
    build = read("app/build.gradle.kts")
    m = re.search(r'versionName\s*=\s*"([^"]+)"', build)
    declared = m.group(1) if m else ""
    check(declared != "", "cannot read versionName from app/build.gradle.kts", failures)
    if declared:
        for path in ("metadata/app.flit.share.yml", "harness/build.gradle.kts"):
            text = read(path)
            check(declared in text, f"{path} does not carry declared version {declared}", failures)
        check(
            "License: GPL-3.0-or-later" in read("metadata/app.flit.share.yml"),
            "metadata Licence field is not GPL-3.0-or-later",
            failures,
        )

    # 5. Count integrity: every current-tense 1,024 statement, no bare historical figure.
    check(str(CURRENT_COUNT) in blob or f"{CURRENT_COUNT:,}" in blob,
          "current inventory not present in docs", failures)
    for path, text in docs.items():
        lines = text.splitlines()
        for n, line in enumerate(lines, 1):
            if not re.search(r"\b(778|769|714|588|302|356|519)\b", line):
                continue
            low = line.lower()
            if not re.search(r"\bcurrent\b|\bnow\b|\bshipped\b", low):
                continue
            # "current-member set" is a protocol term, not a rig-status claim.
            if "current-member" in low or "current source" in low:
                continue
            window = " ".join(lines[max(0, n - 3):min(len(lines), n + 2)]).lower()
            if re.search(r"historical|projection|at that layer|earlier|stale|no longer", window):
                continue
            failures.append(f"{path}:{n}: historical count presented as current")

    # 6. Evidence boundary: no DEVICE claim for the security wave or download slice.
    for path, text in docs.items():
        lines = text.splitlines()
        for n, line in enumerate(lines, 1):
            if re.search(r"device (evidence|walk).{0,60}(security wave|download)", line, re.I):
                window = " ".join(lines[max(0, n - 2):min(len(lines), n + 1)]).lower()
                if not re.search(r"\bno\b|\bnot\b|absent|unverified|missing|pending|none", window):
                    failures.append(f"{path}:{n}: unqualified DEVICE claim")

    # 7. Workflow gates: CI must force fresh XML and assert zero skipped.
    rig = docs.get(".github/workflows/rig.yml", "")
    check("--rerun-tasks" in rig, "rig.yml does not force fresh test tasks", failures)
    check("check-test-xml.py" in rig, "rig.yml has no XML assertion step", failures)

    # 7b. The doc gate must never pass while the four-module rig is red.
    xml_check = subprocess.run(
        [sys.executable, str(ROOT / "scripts/check-test-xml.py")],
        capture_output=True, text=True,
    )
    check(xml_check.returncode == 0,
          "four-module rig is red - no green claim permitted",
          failures)

    # 8. Source-level invariants for the download slice.
    protocol = read("protocol/src/main/kotlin/app/flit/share/protocol/Protocol.kt")
    check("PATH_DOWNLOAD_LIST" in protocol, "download list route constant missing", failures)
    check("PATH_DOWNLOAD_FILE" in protocol, "download file route constant missing", failures)
    core = read("protocol/src/main/kotlin/app/flit/share/protocol/server/ServerCore.kt")
    check("downloadApiEnabled" in core, "v2.2 download advertisement bit missing", failures)
    check(
        "download = config.downloadApiEnabled" in core,
        "v2.2 advertisement no longer reads downloadApiEnabled",
        failures,
    )

    if failures:
        print("PRECOMMIT: FAIL")
        for f in failures:
            print(" -", f)
        return 1
    print("PRECOMMIT: PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
