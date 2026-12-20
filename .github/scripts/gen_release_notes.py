#!/usr/bin/env python3
import pathlib
import subprocess as sp
import sys


def git_out(*args: str) -> str:
    r = sp.run(["git", *args], capture_output=True, text=True)
    return r.stdout.strip() if r.returncode == 0 else ""


def main() -> None:
    ver = sys.argv[1] if len(sys.argv) > 1 else "dev"
    sha = sys.argv[2] if len(sys.argv) > 2 else ""

    prev_tag = git_out("rev-parse", "--verify", "refs/tags/latest")
    head_sha = git_out("rev-parse", "HEAD")
    has_prev_range = bool(prev_tag and head_sha and prev_tag != head_sha and git_out("merge-base", prev_tag, "HEAD"))

    if has_prev_range:
        changed = git_out("diff", "--name-only", f"{prev_tag}..HEAD").splitlines()
    else:
        changed = git_out("diff-tree", "--no-commit-id", "--name-only", "-r", "HEAD").splitlines()

    lines: list[str] = []
    cl = pathlib.Path("CHANGELOG.md")
    if "CHANGELOG.md" in changed and cl.exists():
        in_sec = False
        for raw in cl.read_text("utf-8", errors="replace").splitlines():
            s = raw.strip()
            if s.startswith("## "):
                if in_sec:
                    break
                in_sec = True
                continue
            if in_sec and s:
                if s.startswith(("- ", "* ")):
                    s = "• " + s[2:].strip()
                lines.append(s)

    if not lines:
        if has_prev_range:
            log_raw = git_out("log", "--no-merges", "--pretty=format:• %s", f"{prev_tag}..HEAD")
            lines = [x.strip() for x in log_raw.splitlines() if x.strip()][:12]
        if not lines:
            subj = git_out("log", "-1", "--pretty=format:%s")
            body = git_out("log", "-1", "--pretty=format:%b")
            if subj:
                lines.append(f"• {subj}")
            for bl in body.splitlines():
                bs = bl.strip()
                if bs:
                    lines.append(bs if bs.startswith("•") else f"• {bs.lstrip('-* ')}")

    out: list[str] = []
    if lines:
        out.append("Что нового:")
        out.extend(lines)
        out.append("")
    footer = f"Сборка v{ver} ({sha})" if sha and sha not in ver else f"Сборка v{ver}"
    out.append(footer)
    print("\n".join(out))


if __name__ == "__main__":
    main()
