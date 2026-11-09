#!/usr/bin/env python3
"""G12-lite: scan the original product roots and .kt/.go/.ts source files.

Match ASCII markers case-insensitively anywhere, including identifiers, tests,
lab sources and comments. Only the xposed occurrence inside the complete word
exposed is benign. Never exempt the rest of that line or add a directory bypass.
Exit 0 = clean, 1 = marker found, 2 = incomplete/invalid scan. Standard library
only; this checks text and never imports or executes the scanned product code.
"""

import argparse
import os
from pathlib import Path
import re
import stat
import sys
import unicodedata


ROOTS = ("android", "server", "admin", "protocol", "infra")
SUFFIXES = (".kt", ".go", ".ts")
MARKERS = re.compile(r"frida|xposed|dexclassloader", re.IGNORECASE | re.ASCII)


def _identifier_char(char):
    # Do not mistake identifier suffixes/prefixes for a complete English word.
    category = unicodedata.category(char)
    return char.isalnum() or char in "_$" or category.startswith("M") or category in ("Pc", "Cf")


def marker_matches(text):
    """Yield every forbidden occurrence, excluding only the complete exposed word."""
    for match in MARKERS.finditer(text):
        start, end = match.span()
        if match.group().lower() == "xposed" and start > 0 and text[start - 1] in "eE":
            word_start = start - 1
            before = word_start > 0 and _identifier_char(text[word_start - 1])
            after = end < len(text) and _identifier_char(text[end])
            if not before and not after:
                continue
        yield match


def _require_regular(path, directory=False):
    info = path.lstat()
    linked = stat.S_ISLNK(info.st_mode) or (
        getattr(info, "st_file_attributes", 0)
        & getattr(stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0)
    )
    expected = stat.S_ISDIR if directory else stat.S_ISREG
    if linked or not expected(info.st_mode):
        raise OSError(f"G12 requires a regular {'directory' if directory else 'file'}: {path}")


def _walk_error(error):
    raise error


def scan_repository(repo_root):
    """Return (file count, path/line/column/marker tuples); fail on incomplete reads."""
    repo_root = Path(repo_root)
    count = 0
    findings = []
    for root_name in ROOTS:
        root = repo_root / root_name
        # Every original root is required; a missing checkout must not pass.
        _require_regular(root, directory=True)
        for directory, dirs, files in os.walk(root, onerror=_walk_error, followlinks=False):
            dirs.sort()
            for name in dirs:
                # Fail rather than silently skipping linked directories.
                _require_regular(Path(directory) / name, directory=True)
            for name in sorted(files):
                path = Path(directory) / name
                if path.suffix not in SUFFIXES:
                    continue
                _require_regular(path)
                count += 1
                with path.open(encoding="utf-8", errors="strict") as source:
                    for line_number, line in enumerate(source, 1):
                        for match in marker_matches(line):
                            findings.append((path.relative_to(repo_root).as_posix(),
                                             line_number, match.start() + 1, match.group()))
    if not count:
        raise OSError("G12 found no .kt/.go/.ts source files in the required roots")
    return count, findings


def main(argv=None, *, repo_root=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.parse_args(argv)  # No CLI override for roots, suffixes or allowlists.
    root = Path(repo_root) if repo_root is not None else Path(__file__).resolve().parents[1]
    try:
        count, findings = scan_repository(root)
    except (OSError, UnicodeError) as error:
        print(f"G12 scan incomplete: {error}", file=sys.stderr)
        return 2
    for path, line, column, marker in findings:
        print(f"{path}:{line}:{column}: forbidden G12 marker {marker}")
    if findings:
        print(f"G12 rejected {len(findings)} marker(s) in {count} source files.", file=sys.stderr)
        return 1
    print(f"G12 passed: scanned {count} source files across {', '.join(ROOTS)}.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
