"""The commit-msg rules of this repository.

Run by `task prose:commit-msg` from the commit-msg hook.

Every message, the ones git generates included (Merge, Revert, fixup!, squash!,
amend!), must carry no agent attribution and no em or en dash. The others also
follow Conventional Commits: `type(topic)!: description`, at most 72 characters,
a lowercase description, a blank line before the body and body lines of at most
100 characters (a line without spaces, a long URL, is exempt).
"""

import re
import sys
from pathlib import Path

TYPES = (
    "feat",
    "fix",
    "docs",
    "style",
    "refactor",
    "perf",
    "test",
    "build",
    "ci",
    "chore",
    "revert",
)
SUBJECT = re.compile(rf"^({'|'.join(TYPES)})(\([a-z0-9._/-]+\))?!?: [^ ].*")
GENERATED = re.compile(r"^(Merge|Revert|fixup!|squash!|amend!) ")
ATTRIBUTION = re.compile(
    r"^(co-authored-by|claude-session|generated-by):"
    r"|generated with \[?(claude|opencode|codex)"
    r"|https://claude\.ai/code/session",
    re.IGNORECASE | re.MULTILINE,
)
DASHES = (chr(0x2013), chr(0x2014))  # en dash, em dash
SCISSORS = "# ------------------------ >8 ------------------------"
MAX_SUBJECT = 72
MAX_BODY_LINE = 100


def message_lines(text: str) -> list[str]:
    """Return the lines git keeps: no comment lines, nothing below the scissors line."""
    kept: list[str] = []
    for line in text.splitlines():
        if line.startswith(SCISSORS):
            break
        if not line.startswith("#"):
            kept.append(line)
    while kept and not kept[-1].strip():
        kept.pop()
    return kept


def _subject_problems(subject: str) -> list[str]:
    if not SUBJECT.match(subject):
        return [
            "subject must be 'type(topic): message' with type one of " + ", ".join(TYPES),
        ]
    out: list[str] = []
    if len(subject) > MAX_SUBJECT:
        out.append(f"subject is {len(subject)} characters, keep it at most {MAX_SUBJECT}")
    if re.match(r"^[^:]+: [A-Z][a-z]", subject):
        out.append("the description after the colon starts lowercase")
    return out


def _body_problems(lines: list[str]) -> list[str]:
    if len(lines) < 2:  # noqa: PLR2004 (subject plus at least one body line)
        return []
    out: list[str] = []
    if lines[1].strip():
        out.append("leave a blank line between the subject and the body")
    out.extend(
        f"body line {n} is {len(line)} characters, keep it at most {MAX_BODY_LINE}"
        for n, line in enumerate(lines[1:], start=2)
        if len(line) > MAX_BODY_LINE and " " in line.strip()
    )
    return out


def problems(text: str) -> list[str]:
    """List what is wrong with a commit message.

    Args:
        text: The message file as git wrote it.

    Returns:
        One sentence per problem; empty when the message is fine.
    """
    lines = message_lines(text)
    if not lines:
        return ["the message is empty"]
    kept = "\n".join(lines)
    out: list[str] = []
    if ATTRIBUTION.search(kept):
        out.append("no agent attribution of any kind")
    if any(dash in kept for dash in DASHES):
        out.append("no em dash or en dash, use commas, parentheses or colons")
    if GENERATED.match(lines[0]):
        return out
    return out + _subject_problems(lines[0]) + _body_problems(lines)


def main(argv: list[str]) -> int:
    """Check the message file named on the command line.

    Args:
        argv: The arguments after the program name: the message file.

    Returns:
        0 when the message is fine, 1 when it is not, 2 on wrong usage.
    """
    if len(argv) != 1:
        sys.stderr.write("usage: commit_msg.py <message file>\n")
        return 2
    found = problems(Path(argv[0]).read_text(encoding="utf-8"))
    for problem in found:
        sys.stderr.write(f"commit-msg: {problem}\n")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
