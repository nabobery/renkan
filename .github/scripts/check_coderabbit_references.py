"""Fail when a CodeRabbit document names a tracked file or symbol that no longer exists.

A symbol counts as present when its name appears anywhere in tracked files other than Markdown
and the CodeRabbit configuration, so reusing the name elsewhere hides a rename.
"""

import re
import subprocess
import sys
from pathlib import Path

CONFIG = ".coderabbit.yaml"
DOCUMENTS = ("instructions", "pre-merge-checks")
FILE_SUFFIXES = (".kt", ".kts", ".md", ".toml", ".yaml", ".yml", ".properties", ".xml")

# Names that the documents use for something this repository does not contain.
EXTERNAL = {
    "NewApi",
    "SNAPSHOT",
    "actions/*",
    "actions/checkout",
    "build/",
    "gradle/actions/setup-gradle",
    "latest.release",
    "local.properties",
}

IDENTIFIER = r"[A-Za-z_]\w*"
SYMBOL = re.compile(rf"({IDENTIFIER}(?:\.{IDENTIFIER})*)(\([^()]*\))?")
CAMEL_CASE = re.compile(r"\b[A-Z][a-z0-9]+(?:[A-Z][a-z0-9]*)+\b(?!\.\w)")
SOURCE_FILE = re.compile(r"\b[\w/-]+\.kts?\b")


def git(*arguments):
    result = subprocess.run(["git", *arguments], capture_output=True, check=True)
    return [name.decode() for name in result.stdout.split(b"\0") if name]


def matches_tracked_file(pattern):
    return any(Path(name).is_file() for name in git("ls-files", "-z", "--", f":(glob){pattern}"))


class Repository:
    def __init__(self):
        self.files = [name for name in git("ls-files", "-z") if Path(name).is_file()]
        sources = [
            name for name in self.files
            if not name.endswith(".md") and not name.startswith(".coderabbit")
            and name != ".github/scripts/check_coderabbit_references.py"
        ]
        self.source = "\n".join(
            Path(name).read_bytes().decode("utf-8", errors="ignore") for name in sources
        )

    def has_path(self, path):
        if path.endswith("/"):
            return any(f"/{path}" in f"/{name}" for name in self.files)
        return any(f"/{name}".endswith(f"/{path}") for name in self.files)

    def has_symbol(self, name, called):
        call = r"\s*(?:<[^>]*>)?\s*[({]" if called else r"\b"
        return re.search(rf"\b{re.escape(name)}{call}", self.source) is not None


def missing_reference(span, repository):
    if span in EXTERNAL:
        return None
    if "*" in span and "/" in span:
        return None if matches_tracked_file(span) else "matches no tracked file"
    if re.fullmatch(r"[\w./-]+", span) and ("/" in span or span.endswith(FILE_SUFFIXES)):
        return None if repository.has_path(span) else "is not a tracked file"
    symbol = SYMBOL.fullmatch(span)
    if symbol is None:
        return None
    *owners, name = symbol[1].split(".")
    if not all(repository.has_symbol(owner, called=False) for owner in owners):
        return "names an owner that is not in the source"
    if not repository.has_symbol(name, called=symbol[2] is not None):
        return "is not in the source"
    return None


def document_problems(path, repository):
    text = path.read_text(encoding="utf-8")
    _, front_matter, body = text.split("---\n", 2)
    if re.search(r"^paths:", front_matter, re.MULTILINE):
        patterns = re.findall(r'^  - "([^"]+)"$', front_matter, re.MULTILINE)
        if not patterns or len(patterns) != len(re.findall(r"^\s*- ", front_matter, re.MULTILINE)):
            yield 'has a "paths" entry that is not written as:   - "pattern"'
        for pattern in patterns:
            if not matches_tracked_file(pattern):
                yield f'paths entry "{pattern}" matches no tracked file'
    for span in sorted(set(re.findall(r"`([^`]+)`", body))):
        reason = missing_reference(" ".join(span.split()), repository)
        if reason:
            yield f"`{span}` {reason}"


def config_problems(path, repository):
    text = re.sub(r"^\s*#.*$", "", path.read_text(encoding="utf-8"), flags=re.MULTILINE)
    guidelines = re.findall(r'- files: "([^"]+)"\s+applyTo: "([^"]+)"', text)
    if not guidelines or len(guidelines) != len(re.findall(r"\bfiles:", text)):
        yield 'has a filePatterns entry that is not written as quoted "files" and "applyTo"'
    for files, targets in guidelines:
        for pattern in (*files.split(","), *targets.split(",")):
            if not matches_tracked_file(pattern.strip()):
                yield f'filePatterns entry "{pattern}" matches no tracked file'
    prose = re.sub(r'"[^"]*"', "", text)
    for name in sorted(set(SOURCE_FILE.findall(prose))):
        if not repository.has_path(name):
            yield f"{name} is not a tracked file"
    for name in sorted(set(CAMEL_CASE.findall(prose))):
        if not repository.has_symbol(name, called=False):
            yield f"{name} is not in the source"


def main():
    repository = Repository()
    config = Path(CONFIG)
    documents = [path for kind in DOCUMENTS for path in sorted(Path(".coderabbit", kind).glob("*.md"))]
    if not documents:
        sys.exit("No CodeRabbit documents found. Run this from the repository root.")
    problems = [f"{config}: {problem}" for problem in config_problems(config, repository)]
    for path in documents:
        problems += [f"{path}: {problem}" for problem in document_problems(path, repository)]
    if problems:
        sys.exit("\n".join(problems))
    print(f"Checked {config} and {len(documents)} documents.")


if __name__ == "__main__":
    main()
