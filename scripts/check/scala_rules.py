"""The Scala rules no compiler option or scalafix rule covers, over the tracked sources.

- A file under ``src/main``, or under ``<subproject>/src/main``, has at most 400 lines (tests are
  exempt).
- Every public ``object``, ``class``, ``trait``, ``enum``, ``def``, ``val`` and ``type`` under
  those directories has a Scaladoc comment (``/** ... */``) right above it; annotations may sit in
  between, before it or on its line. Private symbols, members of a private scope, ``override``
  members and definitions local to a method body are exempt; protected members are not.
- A to-do marker names an issue: ``TODO(#123): ...`` (also FIXME).
- No comment line made only of repeated punctuation (a banner).
- No comment line wider than 100 columns, the ``maxColumn`` of ``.scalafmt.conf``: scalafmt
  wraps code but keeps comments as written (``docstrings.wrap = keep``).
- No coverage pragma (``$COVERAGE-OFF$``): coverage exclusions live in ``build.sbt`` only.
- No bare ``@nowarn``: it names the warning it silences with a ``msg=`` or ``cat=`` filter.
- A ``scalafix:ok`` or ``scalafix:off`` names its rule and gives a reason after a semicolon
  (``scalafix:ok DisableSyntax.asInstanceOf; why``): scalafix reads any other text after the
  rule as more rule names, and the suppression then suppresses nothing.

The lexer is line based: it knows block comments, line comments, string literals and
triple-quoted strings, nothing more. It does not see a banner after code on the same line, a
definition on the same line as its Scaladoc, or a block comment opened after code on a line.
scalafmt puts definitions and comments on lines of their own, which is what the rules rely on.

Run as ``python3 -I scripts/check/scala_rules.py`` from the repository root, or with paths.
Python 3 standard library only.
"""

import re
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path

MAX_LINES = 400
MAX_COLUMNS = 100
# The main sources of a subproject one directory down (bench/src/main/...) follow the same rules.
MAIN_PATH = re.compile(r"^(?:[^/]+/)?src/main/")
SUFFIXES = (".scala", ".sbt")

MODIFIERS = (
    "private",
    "protected",
    "override",
    "final",
    "sealed",
    "abstract",
    "case",
    "implicit",
    "inline",
    "lazy",
    "opaque",
    "transparent",
    "infix",
    "open",
)
MODIFIER = r"(?:(?:" + "|".join(MODIFIERS) + r")(?:\[[\w.]+\])?\s+)"
ANNOTATION_PREFIX = r"(?:@[\w.]+(?:\([^)]*\))?\s+)"
DEFINITION = re.compile(
    r"^(?P<indent>\s*)"
    + ANNOTATION_PREFIX
    + r"*(?P<mods>"
    + MODIFIER
    + r"*)(?P<kind>object|class|trait|enum|def|val|type)\b"
)
EXTENSION = re.compile(r"^(?P<indent>\s*)extension\b")
ANNOTATION = re.compile(r"^\s*(?:@[\w.]+(?:\(.*\))?\s*)+$")
MARKER = re.compile(r"\b(TODO|FIXME)\b(?!\(#\d+\): )")
BANNER = re.compile(r"^(?://|/\*+|\*)\s*[-=_*#~+/\\.|]{3,}\s*(?:\*/)?$")
PRAGMA = re.compile(r"\$COVERAGE-(OFF|ON)\$")
BARE_NOWARN = re.compile(r"@(?:[\w.]+\.)?nowarn\b(?!\(\s*\"(?:msg|cat)=)")
RULE = r"[A-Z]\w*(?:\.\w+)?"
SCALAFIX_SUPPRESSION = re.compile(r"scalafix:(?:ok|off)\b")
SCALAFIX_JUSTIFIED = re.compile(
    r"scalafix:(?:ok|off)\s+" + RULE + r"(?:\s*,\s*" + RULE + r")*;\s*\w"
)


@dataclass
class Scope:
    """An open definition: its indentation, and whether its members are exempt."""

    indent: int
    exempt: bool


@dataclass
class Line:
    """One source line with what the lexer knows about it."""

    number: int
    text: str
    code: bool
    comment: bool


def ends_in_string(raw: str, in_string: bool) -> bool:
    """Scan one line and tell whether it ends inside a triple-quoted string.

    Args:
        raw: The line.
        in_string: Whether the line starts inside a triple-quoted string.

    Returns:
        True when a triple-quoted string is still open at the end of the line. A line comment
        outside a string ends the scan, so a quote inside it counts for nothing.
    """
    i = 0
    single = False
    while i < len(raw):
        if in_string:
            if raw.startswith('"""', i):
                in_string = False
                i += 3
                continue
        elif single:
            if raw[i] == "\\":
                i += 1
            elif raw[i] == '"':
                single = False
        elif raw.startswith("//", i):
            break
        elif raw.startswith('"""', i):
            in_string = True
            i += 3
            continue
        elif raw.startswith("'\\", i):
            i += 3
        elif raw[i] == "'" and raw[i + 2 : i + 3] == "'":
            i += 2
        elif raw[i] == '"':
            single = True
        i += 1
    return in_string


def classify(text: str) -> list[Line]:
    """Mark each line as code or comment, leaving out lines inside multiline strings.

    Args:
        text: The source of a Scala file.

    Returns:
        One entry per line: ``code`` when the line starts outside a comment and a string,
        ``comment`` when it is inside a block comment or starts with one.
    """
    lines: list[Line] = []
    in_comment = False
    in_string = False
    for number, raw in enumerate(text.splitlines(), start=1):
        stripped = raw.strip()
        if in_string:
            lines.append(Line(number, raw, code=False, comment=False))
            in_string = ends_in_string(raw, in_string=True)
            continue
        starts_comment = stripped.startswith(("//", "/*"))
        lines.append(Line(number, raw, code=not in_comment, comment=in_comment or starts_comment))
        if in_comment:
            in_comment = "*/" not in raw
        elif stripped.startswith("/*"):
            in_comment = "*/" not in stripped[2:]
        else:
            in_string = ends_in_string(raw, in_string=False)
    return lines


def has_scaladoc(lines: list[Line], index: int) -> bool:
    """Whether a Scaladoc comment ends right above ``lines[index]``, annotations skipped.

    Args:
        lines: The classified lines of the file.
        index: The position of the definition in ``lines``.

    Returns:
        True when the nearest line above that is not an annotation closes a ``/** ... */``.
    """
    above = index - 1
    while above >= 0 and lines[above].code and ANNOTATION.match(lines[above].text):
        above -= 1
    if above < 0 or not lines[above].text.rstrip().endswith("*/"):
        return False
    while above >= 0 and "/*" not in lines[above].text:
        above -= 1
    return above >= 0 and "/**" in lines[above].text


def missing_scaladoc(path: str, lines: list[Line]) -> list[str]:
    """Find the public definitions without Scaladoc in a ``src/main`` file.

    Args:
        path: The repository path, used in the findings.
        lines: The classified lines of the file.

    Returns:
        One finding per undocumented public definition.
    """
    found: list[str] = []
    scopes: list[Scope] = []
    for index, line in enumerate(lines):
        if not line.code or not line.text.strip() or line.comment:
            continue
        # A line that opens with a parenthesis closes a signature over several lines: the
        # definition it closes stays open, so the vals of its body stay local.
        if line.text.lstrip().startswith(")"):
            continue
        indent = len(line.text) - len(line.text.lstrip())
        while scopes and scopes[-1].indent >= indent:
            scopes.pop()
        enclosing_exempt = bool(scopes) and scopes[-1].exempt
        if EXTENSION.match(line.text):
            scopes.append(Scope(indent, exempt=enclosing_exempt))
            continue
        match = DEFINITION.match(line.text)
        if not match:
            continue
        mods = match.group("mods")
        kind = match.group("kind")
        hidden = re.search(r"\b(private|override)\b", mods) is not None
        if not (enclosing_exempt or hidden or has_scaladoc(lines, index)):
            found.append(f"{path}:{line.number}: public {kind} without a Scaladoc comment right above it")
        # The body of a def or val holds local definitions, never public members.
        scopes.append(Scope(indent, exempt=enclosing_exempt or hidden or kind in ("def", "val")))
    return found


def check_file(path: str, text: str) -> list[str]:
    """Apply every rule to one file.

    Args:
        path: The repository path, which decides whether the ``src/main`` rules apply.
        text: The content of the file.

    Returns:
        The findings, each ``<path>:<line>: <rule>``; empty when the file passes.
    """
    found: list[str] = []
    lines = classify(text)
    main = MAIN_PATH.match(path) is not None and path.endswith(".scala")
    if main and len(lines) > MAX_LINES:
        found.append(f"{path}:1: {len(lines)} lines, over the limit of {MAX_LINES} for src/main")
    for line in lines:
        if MARKER.search(line.text):
            found.append(f"{path}:{line.number}: to-do marker must read 'TODO(#<issue>): ...'")
        if PRAGMA.search(line.text):
            found.append(f"{path}:{line.number}: coverage pragma, exclude in build.sbt instead")
        if line.code and not line.comment and BARE_NOWARN.search(line.text):
            found.append(f"{path}:{line.number}: bare @nowarn, name the warning with msg= or cat=")
        if SCALAFIX_SUPPRESSION.search(line.text) and not SCALAFIX_JUSTIFIED.search(line.text):
            found.append(f"{path}:{line.number}: scalafix suppression must name its rule and a reason")
        if line.comment and BANNER.match(line.text.strip()):
            found.append(f"{path}:{line.number}: banner comment made only of punctuation")
        if line.comment and len(line.text) > MAX_COLUMNS:
            found.append(
                f"{path}:{line.number}: comment line of {len(line.text)} columns, over {MAX_COLUMNS}"
            )
    if main:
        found.extend(missing_scaladoc(path, lines))
    return found


def tracked_sources() -> list[str]:
    """List the tracked Scala and sbt files.

    Returns:
        The repository paths, from ``git ls-files``.
    """
    patterns = [f"*{suffix}" for suffix in SUFFIXES]
    result = subprocess.run(
        ["git", "ls-files", "--", *patterns], capture_output=True, text=True, check=True
    )
    return [p for p in result.stdout.splitlines() if p]


def main(argv: list[str]) -> int:
    """Check the given paths, or every tracked Scala and sbt file.

    Args:
        argv: The paths to check; empty means every tracked source.

    Returns:
        The exit status: 1 when a rule fails, 0 otherwise.
    """
    paths = argv or tracked_sources()
    found: list[str] = []
    for path in paths:
        if path.endswith(SUFFIXES):
            found.extend(check_file(path, Path(path).read_text(encoding="utf-8")))
    for line in found:
        sys.stderr.write(line + "\n")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
