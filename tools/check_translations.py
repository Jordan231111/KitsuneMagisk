#!/usr/bin/env python3
"""Review Android string translations against a Git revision."""

from __future__ import annotations

import argparse
from collections import defaultdict
import os
from pathlib import Path
import re
import subprocess
import sys
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[1]
MODULES = ("core", "stub-res")
# Locale-only qualifiers, including values-pt-rBR and values-b+sr+Latn.
LOCALE = re.compile(r"values-((?!car$)[a-z]{2,3}(?:-r[A-Z]{2})?|b\+[a-zA-Z0-9]+(?:\+[a-zA-Z0-9]+)*)")


def git(root: Path, *args: str) -> bytes:
    return subprocess.run(["git", *args], cwd=root, check=True, capture_output=True).stdout


def read_catalog(root: Path, module: str, commit: str | None):
    directory = Path("app", module, "src/main/res")
    if commit:
        names = git(root, "ls-tree", "-rz", "--name-only", commit, "--", directory.as_posix())
        paths = [Path(os.fsdecode(name)) for name in names.split(b"\0") if name]
    else:
        paths = [file.relative_to(root) for file in (root / directory).glob("values*/*.xml")]

    catalog = {}
    for path in sorted(paths):
        if path.parent.parent != directory or path.suffix != ".xml":
            continue
        qualifier = path.parent.name
        match = LOCALE.fullmatch(qualifier)
        if qualifier != "values" and not match:
            continue
        locale = match[1] if match else ""
        strings = catalog.setdefault(locale, {})
        source = f"{commit}:{path.as_posix()}" if commit else path.as_posix()
        data = git(root, "show", source) if commit else (root / path).read_bytes()
        try:
            resources = ET.fromstring(data)
        except ET.ParseError as exc:
            raise ValueError(f"{source}: {exc}") from exc
        if resources.tag != "resources":
            raise ValueError(f"{source}: expected a <resources> root")
        for entry in resources:
            if entry.tag != "string" and not (entry.tag == "item" and entry.get("type") == "string"):
                continue
            name = entry.get("name")
            if not name or name in strings:
                raise ValueError(f"{source}: missing or duplicate string name {name!r}")
            # Compare wording across files and markup, ignoring line wrapping and comments.
            wording = re.sub(r"[ \t\r\n]+", " ", "".join(entry.itertext())).strip(" ")
            strings[name] = None if not locale and entry.get("translatable") == "false" else wording
    return catalog


def review(root: Path, base: str, locale: str | None, all_missing: bool) -> str:
    commit = git(root, "rev-parse", "--verify", "--end-of-options", f"{base}^{{commit}}").decode().strip()
    lines = [f"Comparing {commit} with the working tree"]
    matched_locale = False
    for module in MODULES:
        before = read_catalog(root, module, commit)
        after = read_catalog(root, module, None)
        if not after.get(""):
            raise ValueError(f"{module}: missing default string resources")
        defaults = {name: text for name, text in after[""].items() if text is not None}
        old_defaults = before.get("", {})
        locales = (before.keys() | after.keys()) - {""}
        if locale:
            locales &= {locale}
            if not locales:
                continue
            matched_locale = True

        findings = defaultdict(list)
        fallback_count = 0
        for language in sorted(locales):
            old = before.get(language, {})
            current = after.get(language, {})
            missing = defaults.keys() - current.keys()
            fallback_count += len(missing)
            for key in missing:
                if all_missing or defaults[key] != old_defaults.get(key) or key in old:
                    findings["missing", key].append(language)
            for key in current.keys() - defaults.keys():
                findings["obsolete", key].append(language)
            for key in defaults.keys() & current.keys():
                previous = old_defaults.get(key)
                if previous is not None and previous != defaults[key] and old.get(key) == current[key]:
                    findings["review", key].append(language)

        locale_label = "locale" if len(locales) == 1 else "locales"
        lines.append(f"{module}  {len(defaults)} default strings, {len(locales)} {locale_label}, "
                     f"{fallback_count} missing entries")
        for (status, key), languages in sorted(findings.items()):
            affected = ", ".join(languages)
            if len(languages) == len(locales) and len(locales) > 1:
                affected = f"all {len(locales)} locales"
            lines.append(f"  {status:<8} {key}  [{affected}]")
    if locale and not matched_locale:
        raise ValueError(f"unknown locale {locale!r} in the working tree and base")
    return "\n".join(lines)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", default="HEAD", help="compare this commit with the working tree (default HEAD)")
    parser.add_argument("--locale", help="only report this Android locale qualifier, e.g. zh-rTW")
    parser.add_argument("--all-missing", action="store_true", help="also list existing translation gaps")
    args = parser.parse_args()
    try:
        print(review(ROOT, args.base, args.locale, args.all_missing))
    except subprocess.CalledProcessError as exc:
        print(exc.stderr.decode(errors="replace").strip(), file=sys.stderr)
        return 2
    except (ValueError, OSError) as exc:
        print(exc, file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
