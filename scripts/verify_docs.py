#!/usr/bin/env python3
"""Verify markdown links, subsystem index coverage, and referenced source paths."""

from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

MD_FILES = [
    ROOT / "README.md",
    ROOT / "AGENTS.md",
    ROOT / "CONTRIBUTING.md",
    ROOT / "CHANGELOG.md",
    *sorted((ROOT / "docs").rglob("*.md")),
]

LINK_RE = re.compile(r"\[[^\]]+\]\(([^)]+)\)")
SUBSYSTEM_ROW_RE = re.compile(r"^\|\s*\*\*(S\d{2})\*\*\s*\|", re.MULTILINE)
BACKTICK_PATH_RE = re.compile(r"`([A-Za-z0-9_./-]+\.[A-Za-z0-9_]+)`")


def check_links() -> list[str]:
    errors: list[str] = []
    for md in MD_FILES:
        text = md.read_text(encoding="utf-8")
        for raw_target in LINK_RE.findall(text):
            if raw_target.startswith(("http://", "https://", "mailto:", "#")):
                continue
            target = raw_target.split("#", 1)[0]
            if not target:
                continue
            resolved = (md.parent / target).resolve()
            if not resolved.exists():
                errors.append(f"{md.relative_to(ROOT)}: broken link -> {raw_target}")
    return errors


def check_systems() -> list[str]:
    errors: list[str] = []
    systems_md = ROOT / "docs" / "SYSTEMS.md"
    text = systems_md.read_text(encoding="utf-8")

    ids = SUBSYSTEM_ROW_RE.findall(text)
    if not ids:
        errors.append("docs/SYSTEMS.md: no subsystem rows found")
        return errors

    for sid in ids:
        matches = list((ROOT / "docs" / "systems").glob(f"{sid}-*.md"))
        if len(matches) != 1:
            errors.append(
                f"docs/SYSTEMS.md: expected 1 page for {sid} in docs/systems/, found {len(matches)}"
            )

    for rel_path in BACKTICK_PATH_RE.findall(text):
        if "/" not in rel_path:
            continue
        if not (ROOT / rel_path).exists():
            errors.append(f"docs/SYSTEMS.md: missing source path `{rel_path}`")

    return errors


def main() -> int:
    errors = [*check_links(), *check_systems()]
    if errors:
        for err in errors:
            print(f"ERROR: {err}", file=sys.stderr)
        return 1
    print(f"verify_docs: OK ({len(MD_FILES)} markdown files checked)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
