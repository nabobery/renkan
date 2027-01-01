#!/usr/bin/env python3
"""Fails when Renkan's tests gain a wait that depends on scheduling.

Scans the Kotlin files under shared/src/*Test/, outside comments and string literals, for:

  sleep           Thread.sleep(...)
  spin            Thread.onSpinWait()
  timed-await     a timed .await(n, unit) whose result, which says whether the wait ran out, nothing uses
  reflection      getDeclaredField(...) or privateField(...)

A timed await is read as a whole expression, across lines. Its result counts as used when it is an argument, an
operand, an assignment or a return value, or the last expression of a lambda passed to a call that returns the
lambda's value (run, withContext, async and the like, listed in VALUE_LAMBDAS) whose own result is used, as in
assertTrue(withContext(Dispatchers.IO) { latch.await(1, TimeUnit.SECONDS) }). A lambda passed to anything else,
such as thread, Thread or launch, drops its value whatever the call's own result is used for, and so does a
runCatching whose Result is asked only whether it failed, or a body of a function declared to return Unit or of a
test. A timed await on a bare name, or this.name, whose nearest declaration in scope is a CyclicBarrier throws
instead of returning, so it is not counted.

Existing occurrences are listed in test_waits_baseline.txt beside this script, one per line as
path<TAB>kind<TAB>code, where code is the line the occurrence starts on with its indentation removed. A line may
appear more than once. The check fails on an occurrence the baseline does not list and on a baseline line the tree
no longer has. With a base commit it also fails on a baseline line, or a copy of one, that the baseline at that
commit does not have, so the baseline only ever loses lines. See .agents/skills/renkan-concurrency-tests/SKILL.md
for what to write instead.

  check_test_waits.py                     Checks the repository this script is in against its baseline.
  check_test_waits.py --base-ref REF      Also checks that the baseline lists nothing the baseline at REF does not.
  check_test_waits.py --github-event      As --base-ref, with the base chosen from the GitHub Actions event:
                                          a pull request's merge commit is compared with its first parent, the
                                          base branch; a merge queue group with the commit of the branch it
                                          merges into; a push with the commit the branch held before it. When
                                          that commit cannot be read, as after a force push or for a new branch,
                                          the push is compared with where it left the default branch, and the
                                          check fails when the push is on the default branch itself, since
                                          nothing before it is known.
  check_test_waits.py --root DIR          Checks DIR, with DIR/.github/scripts/test_waits_baseline.txt.
  check_test_waits.py --current           Prints what the tree holds in the baseline's format.
"""

import argparse
import json
import os
import re
import subprocess
import sys
from collections import Counter
from pathlib import Path

BASELINE_NAME = "test_waits_baseline.txt"
BASELINE_PATH = ".github/scripts/" + BASELINE_NAME
UNIT = re.compile(r"(?:[\w.]+\.)?(?:NANOSECONDS|MICROSECONDS|MILLISECONDS|SECONDS|MINUTES|HOURS|DAYS)")
AWAIT = re.compile(r"\.\s*await\s*\(")
PATTERNS = (
    ("sleep", re.compile(r"\bThread\s*\.\s*sleep\s*\(")),
    ("spin", re.compile(r"\bThread\s*\.\s*onSpinWait\s*\(")),
    ("reflection", re.compile(r"\b(?:getDeclaredField|privateField)\s*\(")),
)
ZEROS = re.compile(r"0+")
# Calls whose result is the value of the lambda they take, so that a lambda's last expression is used when they are.
VALUE_LAMBDAS = frozenset({
    "async", "coroutineScope", "let", "run", "runBlocking", "runCatching", "runInterruptible", "supervisorScope",
    "synchronized", "use", "with", "withContext", "withLock", "withTimeout", "withTimeoutOrNull",
})
# Members of the Result that runCatching returns which hand back the lambda's value; any other only says whether it threw.
RESULT_VALUES = frozenset({"getOrDefault", "getOrElse", "getOrNull", "getOrThrow"})
# A function whose expression body ends just before the "=" this matches up to, with its annotations and return type.
FUNCTION_BODY = re.compile(
    r"(?P<head>(?:@\w+(?:\([^()]*\))?\s+|\b(?:private|internal|public|protected|override|open|suspend|inline)\s+)*)"
    r"\bfun\b[^{};=]*\)\s*(?::\s*(?P<type>[^{};=]+?)\s*)?=$",
    re.S,
)
# A name declared by val or var, or as a parameter.
DECLARATION = re.compile(r"\b(?:val|var)\s+(\w+)|[(,]\s*(?:(?:val|var)\s+)?(\w+)\s*:(?!:)")
# What follows a declared name when it is a CyclicBarrier, by its type or what it is set to.
BARRIER_TYPE = re.compile(r"\s*(?::\s*(?:[\w.]+\.)?CyclicBarrier\b|(?::\s*[\w.<>?]+\s*)?=\s*(?:[\w.]+\.)?CyclicBarrier\s*\()")
# What may stand before an expression whose value is then used: an argument, an operand, an assignment or a return.
USED_BEFORE = re.compile(r"(?:[(\[,=!]|&&|\|\||\?:|\breturn)$")
# What may follow such an expression.
USED_AFTER = re.compile(r"^(?:[)\],]|&&|\|\||\?:|==|!=|->)")
# A member access uses the await's own result, but not the result of a call that took the await's lambda.
USED_AFTER_DIRECTLY = re.compile(r"^(?:\.|\?\.|!!)")
CLOSING = {")": "(", "]": "[", "}": "{"}
OPENING = {value: key for key, value in CLOSING.items()}


def blank_comments_and_strings(text):
    """[text] with every comment and string or character literal replaced by spaces, keeping lines and offsets."""
    out = list(text)
    n = len(text)

    def blank(start, end):
        for k in range(start, min(end, n)):
            if out[k] != "\n":
                out[k] = " "

    def string_end(start, raw):
        """The index just past the string literal opening at [start]."""
        j = start + (3 if raw else 1)
        while j < n:
            if raw and text.startswith('"""', j):
                j += 3
                while j < n and text[j] == '"':
                    j += 1
                return j
            if not raw and text[j] == "\\":
                j += 2
                continue
            if not raw and text[j] in '"\n':
                return j + 1
            if text.startswith("${", j):
                depth = 0
                while j < n:
                    if text[j] == "{":
                        depth += 1
                    elif text[j] == "}":
                        depth -= 1
                        if depth == 0:
                            break
                    elif text[j] == '"':
                        j = string_end(j, text.startswith('"""', j)) - 1
                    elif text[j] == "'":
                        j = char_end(j) - 1
                    elif text.startswith("//", j) or text.startswith("/*", j):
                        j = comment_end(j) - 1
                    j += 1
            j += 1
        return n

    def char_end(start):
        """The index just past the character literal opening at [start]."""
        close = text.find("'", start + 3 if text[start + 1 : start + 2] == "\\" else start + 2)
        return n if close < 0 else close + 1

    def comment_end(start):
        """The index just past the comment opening at [start], a line comment ending before its newline."""
        if text.startswith("//", start):
            end = text.find("\n", start)
            return n if end < 0 else end
        depth, end = 1, start + 2
        while end < n and depth:
            if text.startswith("/*", end):
                depth, end = depth + 1, end + 2
            elif text.startswith("*/", end):
                depth, end = depth - 1, end + 2
            else:
                end += 1
        return end

    i = 0
    while i < n:
        if text.startswith("//", i) or text.startswith("/*", i):
            end = comment_end(i)
        elif text[i] == '"':
            end = string_end(i, text.startswith('"""', i))
        elif text[i] == "'":
            end = char_end(i)
        else:
            i += 1
            continue
        blank(i, end)
        i = end
    return "".join(out)


def matching(text, index):
    """The index of the bracket that matches the one at [index], searching the way it opens or closes."""
    bracket = text[index]
    if bracket in OPENING:
        step, other = 1, OPENING[bracket]
    else:
        step, other = -1, CLOSING[bracket]
    depth = 0
    i = index
    while 0 <= i < len(text):
        if text[i] == bracket:
            depth += 1
        elif text[i] == other:
            depth -= 1
            if depth == 0:
                return i
        i += step
    return None


def skip_space_back(text, i):
    while i > 0 and text[i - 1].isspace():
        i -= 1
    return i


def expression_start(text, end):
    """Where the call chain ending just before [end] begins, such as a.b(c)[d] or scope.launch(x), or [end] if none."""
    start = end
    i = skip_space_back(text, end)
    while True:
        consumed = False
        while i > 0:
            c = text[i - 1]
            if c in CLOSING:
                opened = matching(text, i - 1)
                if opened is None:
                    return start
                i, consumed = opened, True
            elif c.isalnum() or c in "_$":
                i, consumed = i - 1, True
            elif c == ">" and type_arguments_start(text, i) is not None:
                i = type_arguments_start(text, i)
            elif text[i - 2 : i] == "!!":
                i -= 2
            else:
                break
        if not consumed:
            return start
        start = i
        j = skip_space_back(text, i)
        if j > 0 and text[j - 1] == ".":
            i = skip_space_back(text, j - 1)
            if i > 0 and text[i - 1] == "?":
                i -= 1
            continue
        return start


def type_arguments_start(text, end):
    """Where the type arguments that end with the ">" just before [end] begin, as in run<Boolean>, or None."""
    depth, i = 0, end - 1
    while i >= 0:
        if text[i] == ">":
            depth += 1
        elif text[i] == "<":
            depth -= 1
            if depth == 0:
                break
        elif not (text[i].isalnum() or text[i] in "_.,?* \t"):
            return None
        i -= 1
    if i <= 0 or not (text[i - 1].isalnum() or text[i - 1] == "_"):
        return None
    return i


def lambda_call(text, brace):
    """The name, start and end of the call that takes the lambda opening at [brace], after or inside its parentheses."""
    i = skip_space_back(text, brace)
    if text[i - 1 : i] in ("(", ","):
        paren = enclosing_paren(text, i)
        close = None if paren is None else matching(text, paren)
        if close is None:
            return None, brace, brace
        return callee(text, paren + 1, inside=True), expression_start(text, close + 1), close + 1
    return callee(text, brace), expression_start(text, brace), matching(text, brace) + 1


def enclosing_paren(text, at):
    """The index of the parenthesis that opens the argument list [at] is in, or None."""
    depth, i = 0, at - 1
    while i >= 0:
        c = text[i]
        if c in CLOSING:
            depth += 1
        elif c in OPENING:
            if depth == 0:
                return i if c == "(" else None
            depth -= 1
        i -= 1
    return None


def is_used(text, start, end, through_lambda=False, depth=0):
    """Whether the value of the expression text[start:end] is used, following a lambda's value out to its call."""
    if depth >= 8:
        return False
    group = grouping_around(text, start, end)
    if group is not None:
        return is_used(text, *group, through_lambda=through_lambda, depth=depth + 1)
    branch = conditional_around(text, start, end)
    if branch is not None:
        return is_used(text, *branch, depth=depth + 1)
    before = text[: skip_space_back(text, start)]
    if USED_BEFORE.search(before):
        return not returned_from_a_unit_function(before)
    after = text[end:].lstrip()
    if USED_AFTER.search(after) or (not through_lambda and USED_AFTER_DIRECTLY.search(after)):
        return True
    if not after.startswith("}"):
        return False
    close = len(text) - len(after)
    opened = matching(text, close)
    if opened is None:
        return False
    branch = conditional_around(text, opened, close + 1)
    if branch is not None:
        return is_used(text, *branch, depth=depth + 1)
    name, call, call_end = lambda_call(text, opened)
    if call == opened or name not in VALUE_LAMBDAS:
        return False
    if name == "runCatching":
        return result_value_is_used(text, call, call_end, depth)
    return is_used(text, call, call_end, through_lambda=True, depth=depth + 1)


def grouping_around(text, start, end):
    """The bounds of the parentheses that only group text[start:end], which pass its value on, or None."""
    i = skip_space_back(text, start)
    if i == 0 or text[i - 1] != "(":
        return None
    close = matching(text, i - 1)
    if close is None or text[end:close].strip():
        return None
    before = text[: skip_space_back(text, i - 1)]
    if not re.search(r"(?:\belse|->)$", before) and before and (before[-1].isalnum() or before[-1] in "_)]>?!"):
        return None
    return i - 1, close + 1


def conditional_around(text, start, end):
    """The bounds of the if or when expression that text[start:end] is a branch of, so its value is the branch's, or None."""
    before_end = skip_space_back(text, start)
    if text[before_end - 1 : before_end] == ")":
        opened = matching(text, before_end - 1)
        keyword = None if opened is None else re.search(r"\bif\s*$", text[:opened])
        if keyword is not None:
            otherwise = re.match(r"\s*else\b", text[end:])
            return None if otherwise is None else (keyword.start(), branch_end(text, end + otherwise.end()))
    otherwise = re.search(r"\belse$", text[:before_end])
    if otherwise is not None:
        then_start = if_before_else(text, otherwise.start())
        return None if then_start is None else (then_start, end)
    if text[:before_end].endswith("->"):
        brace = enclosing_brace(text, start)
        if brace is None:
            return None
        i = skip_space_back(text, brace)
        if text[i - 1 : i] == ")":
            opened = matching(text, i - 1)
            if opened is None:
                return None
            i = skip_space_back(text, opened)
        keyword = re.search(r"\bwhen$", text[:i])
        close = matching(text, brace)
        if keyword is None or close is None:
            return None
        return keyword.start(), close + 1
    return None


def branch_end(text, i):
    """Where the branch that starts at [i], after an else, ends."""
    j = len(text) - len(text[i:].lstrip())
    if text.startswith("{", j):
        close = matching(text, j)
        return len(text) if close is None else close + 1
    depth, k = 0, j
    while k < len(text):
        c = text[k]
        if c in OPENING:
            depth += 1
        elif c in CLOSING:
            if depth == 0:
                break
            depth -= 1
        elif depth == 0 and c in ",;\n":
            break
        k += 1
    return skip_space_back(text, k)


def if_before_else(text, at):
    """Where the if whose then branch ends just before the else at [at] begins, or None."""
    i = skip_space_back(text, at)
    if text[i - 1 : i] == "}":
        opened = matching(text, i - 1)
        if opened is None:
            return None
        i = skip_space_back(text, opened)
    else:
        start = expression_start(text, i)
        if start == i:
            return None
        i = skip_space_back(text, start)
    if text[i - 1 : i] != ")":
        return None
    opened = matching(text, i - 1)
    keyword = None if opened is None else re.search(r"\bif\s*$", text[:opened])
    return None if keyword is None else keyword.start()


def enclosing_brace(text, at):
    """The index of the brace that opens the block [at] is in, or None."""
    depth, i = 0, at - 1
    while i >= 0:
        c = text[i]
        if c in CLOSING:
            depth += 1
        elif c in OPENING:
            if depth == 0:
                return i if c == "{" else None
            depth -= 1
        i -= 1
    return None


def returned_from_a_unit_function(before):
    """Whether [before] ends with the "=" of a function body whose value is dropped: declared Unit, or a test's."""
    if not before.endswith("=") or before.endswith(("==", "!=", "<=", ">=")):
        return False
    function = FUNCTION_BODY.search(before[-2000:])
    if function is None:
        return False
    declared = function.group("type")
    if declared is not None:
        return declared.strip() in ("Unit", "kotlin.Unit")
    return re.search(r"@Test\b", function.group("head")) is not None


def result_value_is_used(text, call, end, depth):
    """Whether the value inside the Result that the runCatching call text[call:end] returns is taken out and used."""
    group = grouping_around(text, call, end)
    while group is not None:
        call, end = group
        group = grouping_around(text, call, end)
    member = re.match(r"\s*\??\.\s*(\w+)", text[end:])
    if member is None:
        return is_used(text, call, end, through_lambda=True, depth=depth + 1)
    if member.group(1) not in RESULT_VALUES:
        return False
    stop = end + member.end()
    for bracket in "({":
        rest = text[stop:]
        if rest.lstrip()[:1] != bracket:
            continue
        closing = matching(text, stop + len(rest) - len(rest.lstrip()))
        if closing is None:
            return False
        stop = closing + 1
    return is_used(text, call, stop, depth=depth + 1)


def callee(text, brace, inside=False):
    """The name of the function called with the lambda that opens at [brace], or None if it is not an argument. With
    [inside], [brace] is just past the parenthesis that opens the call's arguments."""
    i = skip_space_back(text, brace - 1 if inside else brace)
    if not inside and i > 0 and text[i - 1] == ")":
        opened = matching(text, i - 1)
        if opened is None:
            return None
        i = skip_space_back(text, opened)
    arguments = type_arguments_start(text, i) if text[i - 1 : i] == ">" else None
    if arguments is not None:
        i = skip_space_back(text, arguments)
    name = re.search(r"(\w+)$", text[:i])
    return name.group(1) if name else None


def declaration_scope(code, at):
    """The offsets between which a name declared at [at] can be seen, the rest of its block or a function's body, and
    whether it is a member of a class."""
    i, depth = at - 1, 0
    while i >= 0:
        if code[i] in CLOSING:
            depth += 1
        elif code[i] in OPENING:
            if depth == 0:
                break
            depth -= 1
        i -= 1
    if i < 0:
        return at, len(code), False
    header = re.split(r"[;{}]", code[:i])[-1]
    member = re.search(r"\b(?:class|object|interface)\b", header) is not None and re.search(r"\bfun\b", header) is None
    if code[i] == "{":
        end = matching(code, i)
        return i if member else at, len(code) if end is None else end, member
    if code[i] == "(":
        close = matching(code, i)
        body = -1 if close is None else code.find("{", close)
        end = None if body < 0 else matching(code, body)
        return i if member else at, len(code) if end is None else end, member
    return at, len(code), False


def top_level_arguments(inside):
    """The arguments of a call whose text between its parentheses is [inside]."""
    arguments, depth, current = [], 0, []
    for c in inside:
        if c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
        if c == "," and depth == 0:
            arguments.append("".join(current))
            current = []
        else:
            current.append(c)
    arguments.append("".join(current))
    arguments = [argument.strip() for argument in arguments]
    return arguments[:-1] if len(arguments) > 1 and not arguments[-1] else arguments


def declarations(code):
    """Each name [code] declares, as (name, first, last, is a CyclicBarrier, is a member), where first and last bound
    its scope."""
    found = []
    for match in DECLARATION.finditer(code):
        group = 1 if match.group(1) else 2
        first, last, member = declaration_scope(code, match.start(group))
        found.append((match.group(group), first, last, BARRIER_TYPE.match(code, match.end(group)) is not None, member))
    return found


def is_a_barrier(declared, receiver, at):
    """Whether [receiver], the text before a timed await at [at], names a CyclicBarrier where it stands."""
    bare = re.fullmatch(r"(this\.)?(\w+)\??", re.sub(r"\s+", "", receiver).replace("!!", ""))
    if bare is None:
        return False
    visible = [
        declaration for declaration in declared
        if declaration[0] == bare.group(2) and declaration[1] <= at < declaration[2] and (declaration[4] or not bare.group(1))
    ]
    return bool(visible) and max(visible, key=lambda declaration: declaration[1])[3]


def discarded_timed_awaits(code):
    """The offsets in [code], already blanked, of timed awaits whose result nothing uses."""
    declared = declarations(code)
    found = []
    for match in AWAIT.finditer(code):
        open_paren = match.end() - 1
        close_paren = matching(code, open_paren)
        if close_paren is None:
            continue
        arguments = top_level_arguments(code[open_paren + 1 : close_paren])
        if len(arguments) != 2 or not UNIT.fullmatch(arguments[1]):
            continue
        dot = match.start()
        if dot > 0 and code[dot - 1] == "?":
            dot -= 1
        start = expression_start(code, dot)
        if is_a_barrier(declared, code[start:dot], dot):
            continue
        if not is_used(code, start, close_paren + 1):
            found.append(match.start())
    return found


def occurrences(root):
    """Every occurrence under [root]'s test sources, as (path, kind, code), in file order."""
    found = []
    for path in sorted(root.glob("shared/src/*Test/**/*.kt")):
        relative = path.relative_to(root).as_posix()
        text = path.read_text(encoding="utf-8")
        code = blank_comments_and_strings(text)
        lines = text.splitlines()
        starts = [(match.start(), kind) for kind, pattern in PATTERNS for match in pattern.finditer(code)]
        starts += [(offset, "timed-await") for offset in discarded_timed_awaits(code)]
        for offset, kind in sorted(starts):
            found.append((relative, kind, lines[code.count("\n", 0, offset)].strip()))
    return found


def parse_baseline(text, where):
    entries = Counter()
    for number, line in enumerate(text.splitlines(), 1):
        if not line.strip() or line.startswith("#"):
            continue
        parts = line.split("\t", 2)
        if len(parts) != 3:
            raise SystemExit(f"{where}:{number}: expected path<TAB>kind<TAB>code, found {line!r}")
        entries[tuple(parts)] += 1
    return entries


def read_baseline(path):
    if not path.exists():
        return Counter()
    return parse_baseline(path.read_text(encoding="utf-8"), path)


def baseline_at(root, ref):
    """The baseline as commit [ref] has it, or None when that commit has none."""
    shown = subprocess.run(
        ["git", "-C", str(root), "show", f"{ref}:{BASELINE_PATH}"], capture_output=True, text=True, encoding="utf-8"
    )
    if shown.returncode == 0:
        return parse_baseline(shown.stdout, f"{ref}:{BASELINE_PATH}")
    known = subprocess.run(["git", "-C", str(root), "rev-parse", "--verify", "--quiet", f"{ref}^{{commit}}"], capture_output=True)
    if known.returncode == 0:
        return None
    raise SystemExit(f"Cannot read {ref}, to compare the baseline with: {shown.stderr.strip()}")


def git(root, *arguments):
    return subprocess.run(["git", "-C", str(root), *arguments], capture_output=True, text=True, encoding="utf-8")


def base_ref_for_event(root, event_name, event):
    """The commit whose baseline the tree's may only lose lines from, for a GitHub Actions [event_name] and [event]."""
    if event_name in ("pull_request", "pull_request_target"):
        return "HEAD^1"
    if event_name == "merge_group":
        # A queued group holds every pull request ahead of it in the queue, on top of the branch it merges into.
        base = (event.get("merge_group") or {}).get("base_sha") or ""
        if not base or git(root, "cat-file", "-e", f"{base}^{{commit}}").returncode != 0:
            raise SystemExit(f"The merge group's base commit ({base or 'none'}) cannot be read.")
        return base
    if event_name != "push":
        raise SystemExit(f"No commit to compare the waits baseline with for a {event_name} event.")
    before = event.get("before") or ""
    if before and not ZEROS.fullmatch(before) and git(root, "cat-file", "-e", f"{before}^{{commit}}").returncode == 0:
        return before
    default = (event.get("repository") or {}).get("default_branch") or "main"
    merge_base = git(root, "merge-base", "HEAD", f"origin/{default}")
    head = git(root, "rev-parse", "HEAD")
    if merge_base.returncode != 0 or merge_base.stdout.strip() == head.stdout.strip():
        raise SystemExit(
            f"The commit before this push ({before or 'none'}) cannot be read and the push is already on origin/{default}, "
            "so nothing shows what the waits baseline held before it. Check that the push removed no waits from the "
            "check, then run this again once a later push has a readable commit before it."
        )
    return merge_base.stdout.strip()


def format_entry(entry):
    return "\t".join(entry)


def check(root, baseline_path, base=None, base_ref=None):
    """The problems the tree under [root] has against [baseline_path] and, if given, the [base] baseline."""
    current = Counter(occurrences(root))
    baseline = read_baseline(baseline_path)
    problems = []
    for entry, count in sorted((current - baseline).items()):
        path, kind, code = entry
        problems.append(f"{path}: new {kind} wait ({count}x): {code}")
    for entry, count in sorted((baseline - current).items()):
        problems.append(f"{baseline_path.name}: stale entry ({count}x), remove it: {format_entry(entry)}")
    if base is not None:
        for entry, count in sorted((baseline - base).items()):
            problems.append(
                f"{baseline_path.name}: entry added since {base_ref} ({count}x), replace the wait instead: {format_entry(entry)}"
            )
    return problems


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[2])
    bases = parser.add_mutually_exclusive_group()
    bases.add_argument("--base-ref", help="a commit whose baseline this one may only lose lines from")
    bases.add_argument("--github-event", action="store_true", help="choose that commit from the GitHub Actions event")
    parser.add_argument("--current", action="store_true", help="print the tree's occurrences in the baseline's format")
    args = parser.parse_args(argv)
    root = args.root.resolve()
    if args.current:
        for entry in occurrences(root):
            print(format_entry(entry))
        return 0
    base = None
    if args.github_event:
        name = os.environ.get("GITHUB_EVENT_NAME", "")
        event_path = os.environ.get("GITHUB_EVENT_PATH")
        event = json.loads(Path(event_path).read_text(encoding="utf-8")) if event_path else {}
        args.base_ref = base_ref_for_event(root, name, event)
        print(f"Comparing the waits baseline with {args.base_ref} for the {name} event.", file=sys.stderr)
    if args.base_ref:
        base = baseline_at(root, args.base_ref)
        if base is None:
            print(f"{args.base_ref} has no {BASELINE_PATH}; only the tree is checked against the baseline.", file=sys.stderr)
    problems = check(root, root / BASELINE_PATH, base, args.base_ref)
    for problem in problems:
        print(problem, file=sys.stderr)
    if problems:
        print(
            "Wait on a signal instead; see .agents/skills/renkan-concurrency-tests/SKILL.md. "
            f"Remove stale lines from {BASELINE_PATH}; never add to it.",
            file=sys.stderr,
        )
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
