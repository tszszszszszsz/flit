#!/usr/bin/env python3
"""Sum JUnit XML results for Flit's four Gradle modules and gate on failures.

With no arguments, scans the four modules' build/test-results directories
(relative to the repository root, i.e. the parent of this script's directory).
Pass one or more directories on the command line to scan those instead.

Only the Python standard library is used. The exit status is 0 only when every
scanned module has zero failures, errors and skipped tests and every directory
was found, contained TEST-*.xml files and parsed cleanly.
"""

import argparse
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

# (label, path relative to the repository root)
DEFAULT_MODULES = [
    ("protocol", "protocol/build/test-results/test"),
    ("core", "core/build/test-results/test"),
    ("app", "app/build/test-results/testDebugUnitTest"),
    ("harness", "harness/build/test-results/test"),
]

COUNTERS = ("tests", "failures", "errors", "skipped")
KNOWN_MODULES = {"protocol", "core", "app", "harness"}
GENERIC_PARTS = {"build", "test-results", "test", "testDebugUnitTest", "binary", "results"}


def repo_root():
    """Repository root is the parent of the directory holding this script."""
    return Path(__file__).resolve().parent.parent


def xml_files(directory):
    """All TEST-*.xml files under directory, sorted and de-duplicated."""
    path = Path(directory)
    if not path.is_dir():
        return []
    return sorted({f for f in path.rglob("TEST-*.xml") if f.is_file()})


def parse_counts(path):
    """Return summed {tests,failures,errors,skipped} from one XML report."""
    root = ET.parse(path).getroot()
    suites = [root] if root.tag == "testsuite" else list(root.iter("testsuite"))
    counts = {name: 0 for name in COUNTERS}
    for suite in suites:
        for name in COUNTERS:
            try:
                counts[name] += int(suite.get(name, "0"))
            except (TypeError, ValueError):
                pass
    return counts


def derive_label(raw, used):
    """Short, unique row label for a caller-supplied directory."""
    path = Path(raw)
    parts = [p for p in path.parts if p not in (".", "/")]
    label = next((p for p in reversed(parts) if p in KNOWN_MODULES), None)
    if label is None:
        label = next(
            (p for p in reversed(parts) if p not in GENERIC_PARTS and not p.startswith("TEST-")),
            None,
        )
    if not label:
        label = str(path)
    base, n = label, 2
    while label in used:
        label = f"{base}-{n}"
        n += 1
    used.add(label)
    return label


def scan(label, directory, problems):
    """Aggregate one directory into a result dict; record issues in problems."""
    row = {"label": label, "dir": str(directory), "files": 0}
    row.update({name: 0 for name in COUNTERS})

    path = Path(directory)
    if not path.is_dir():
        problems.append(f"{label}: directory not found: {directory}")
        return row

    files = xml_files(path)
    if not files:
        problems.append(f"{label}: no TEST-*.xml files in {directory}")
        return row

    for xml in files:
        try:
            counts = parse_counts(xml)
        except ET.ParseError as exc:
            problems.append(f"{label}: malformed XML {xml}: {exc}")
            continue
        row["files"] += 1
        for name in COUNTERS:
            row[name] += counts[name]
    return row


def print_table(rows):
    columns = [("tests", "Tests"), ("failures", "Failures"), ("errors", "Errors"),
               ("skipped", "Skipped"), ("files", "Files")]
    name_w = max([len("Module")] + [len(r["label"]) for r in rows])
    widths = {key: max([len(head)] + [len(str(r[key])) for r in rows])
              for key, head in columns}

    def line(label, values):
        return "  ".join(
            [f"{label:<{name_w}}"]
            + [f"{values[key]:>{widths[key]}}" for key, _ in columns]
        )

    def rule():
        print("-" * (name_w + 2 * len(columns) + sum(widths.values())))

    print(line("Module", {key: head for key, head in columns}))
    rule()
    for row in rows:
        print(line(row["label"], {key: row[key] for key, _ in columns}))

    total = {"label": "TOTAL"}
    for key, _ in columns:
        total[key] = sum(r[key] for r in rows)
    rule()
    print(line(total["label"], {key: total[key] for key, _ in columns}))
    return total


def build_parser():
    root = repo_root()
    defaults = "\n".join(f"  {label:8} {root / rel}" for label, rel in DEFAULT_MODULES)
    parser = argparse.ArgumentParser(
        description="Sum JUnit XML results for Flit's four modules and fail on any "
                    "failure, error, skipped test or unreadable result directory.",
        epilog="Default directories (relative to the repository root):\n"
               f"{defaults}\n\n"
               "Exit status: 0 only if all counters are clean and all directories "
               "parsed; 1 otherwise.",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument(
        "directories", nargs="*", metavar="DIR",
        help="one or more JUnit XML result directories to scan instead of the defaults",
    )
    return parser


def main(argv=None):
    args = build_parser().parse_args(argv)

    if args.directories:
        used, targets = set(), []
        for raw in args.directories:
            targets.append((derive_label(raw, used), raw))
    else:
        root = repo_root()
        targets = [(label, root / rel) for label, rel in DEFAULT_MODULES]

    problems = []
    rows = [scan(label, directory, problems) for label, directory in targets]

    total = print_table(rows)
    for problem in problems:
        print(f"WARNING: {problem}", file=sys.stderr)

    bad = (
        any(row[name] > 0 for row in rows for name in ("failures", "errors", "skipped"))
        or bool(problems)
    )
    print(f"RESULT: {'FAIL' if bad else 'PASS'} "
          f"({total['tests']} tests, {total['failures']} failures, "
          f"{total['errors']} errors, {total['skipped']} skipped)")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
