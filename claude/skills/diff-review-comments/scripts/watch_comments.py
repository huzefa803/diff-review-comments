#!/usr/bin/env python3
"""Watch the Diff Review Comments store and print one line whenever comments for ONE worktree need a reply.

Usage: watch_comments.py <worktree-root> [--interval SECONDS]

Read-only: it never changes the store. Claude reads and answers comments through the IDE's MCP tools;
this script only says *when* to look. A comment needs a reply when it is open and either has no
replies or its last reply is from the user. Each line looks like:

    PENDING worktree=/path count=2 ids=c1a2b3,c4d5e6

A line is printed only when the set of pending comments (or their reply counts) changes, so a reply
from Claude (which makes the last author "claude") quiets it. Errors are printed once per kind.
"""
import glob
import json
import os
import sys
import time


def store_paths():
    home = os.path.expanduser("~")
    patterns = [
        os.path.join(home, "Library/Application Support/JetBrains/*/review-comments/comments.json"),  # macOS
        os.path.join(home, ".config/JetBrains/*/review-comments/comments.json"),  # Linux
        os.path.join(os.environ.get("APPDATA", home), "JetBrains/*/review-comments/comments.json"),  # Windows
    ]
    found = []
    for p in patterns:
        found.extend(glob.glob(p))
    return sorted(set(found))


def pending(path, worktree):
    with open(path, encoding="utf-8") as f:
        data = json.load(f)
    out = []
    for c in data.get("comments", []):
        if c.get("worktree") != worktree or c.get("status") != "open":
            continue
        replies = c.get("replies") or []
        if not replies or replies[-1].get("author") != "claude":
            out.append((c["id"], len(replies)))
    return out


def main():
    args = sys.argv[1:]
    if not args:
        print("ERROR usage: watch_comments.py <worktree-root> [--interval SECONDS]", flush=True)
        return 2
    worktree = os.path.realpath(args[0])
    interval = float(args[args.index("--interval") + 1]) if "--interval" in args else 2.0

    last_state = None  # what was last reported
    last_error = None
    mtimes = {}
    print(f"WATCHING worktree={worktree}", flush=True)
    while True:
        try:
            paths = store_paths()
            current = {p: os.stat(p).st_mtime_ns for p in paths}
            if current != mtimes or last_state is None:
                mtimes = current
                items = []
                for p in paths:
                    items.extend(pending(p, worktree))
                state = tuple(sorted(items))
                if state != last_state:
                    if state:
                        ids = ",".join(i for i, _ in state)
                        print(f"PENDING worktree={worktree} count={len(state)} ids={ids}", flush=True)
                    elif last_state:
                        print(f"CLEAR worktree={worktree} no comments need a reply", flush=True)
                    last_state = state
            last_error = None
        except (OSError, ValueError, KeyError) as e:  # file mid-write, broken JSON, ...
            msg = f"{type(e).__name__}: {e}"
            if msg != last_error:
                print(f"ERROR {msg}", flush=True)
                last_error = msg
            mtimes = {}  # re-read next time
        time.sleep(interval)


if __name__ == "__main__":
    sys.exit(main() or 0)
