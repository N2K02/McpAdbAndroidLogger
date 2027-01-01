#!/usr/bin/env python3
"""Validate separate curated net-change sections for both APK release tracks."""
from pathlib import Path
import re
import sys

PREFIX = re.compile(r"- (?:Added|Fixed|Improved|Changed): [^\n]+")
MAX_BYTES = 4096
VERIFICATION_ONLY = "- Changed: Verification-only rebuild; app behavior is unchanged."


def validated_notes(data: bytes, channel: str) -> str:
    if channel not in ("experimental", "stable"):
        raise ValueError("Unknown release channel")
    if not 1 <= len(data) <= MAX_BYTES:
        raise ValueError("Release notes must be nonempty and at most 4096 bytes")
    text = data.decode("utf-8")
    sections = {}
    current = None
    for line in text.splitlines():
        if line in ("## Experimental", "## Stable"):
            current = line.removeprefix("## ").lower()
            if current in sections:
                raise ValueError("Duplicate release section")
            sections[current] = []
        elif not line:
            continue
        elif current is None:
            raise ValueError("Notes must start with a release section")
        else:
            sections[current].append(line)
    if set(sections) != {"experimental", "stable"}:
        raise ValueError("Both release sections are required")
    for name, lines in sections.items():
        if lines != [VERIFICATION_ONLY] and not 3 <= len(lines) <= 8:
            raise ValueError("Use 3–8 concise bullets, or the explicit verification-only note")
        if VERIFICATION_ONLY in lines and lines != [VERIFICATION_ONLY]:
            raise ValueError("Verification-only note cannot be mixed with feature claims")
        for line in lines:
            if (not PREFIX.fullmatch(line) or not 12 <= len(line) <= 200 or
                    not line.isprintable() or line != line.rstrip() or
                    any(token in line for token in ("http://", "https://", chr(96), "<", ">")) or
                    re.search(r"\b[0-9a-f]{12,40}\b", line)):
                raise ValueError("Use plain Added, Fixed, Improved or Changed bullets, not commit logs or links")
        if len(set(lines)) != len(lines):
            raise ValueError("Duplicate release-note bullet")
    return "\n".join(sections[channel])


if __name__ == "__main__":
    try:
        if len(sys.argv) != 2:
            raise ValueError("Select experimental or stable")
        print(validated_notes(Path("RELEASE_NOTES.md").read_bytes(), sys.argv[1]))
    except (OSError, ValueError) as exc:
        print("Release notes validation failed: " + str(exc), file=sys.stderr)
        sys.exit(1)
