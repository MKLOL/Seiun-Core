#!/usr/bin/env python3
"""Stage one committed core version in each consumer, leaving unrelated edits alone."""
import argparse
from pathlib import Path
import subprocess
import tempfile

CORE = Path(__file__).resolve().parents[1]


def git(directory, *args):
    return subprocess.check_output(["git", "-C", str(directory), *args], text=True).strip()


def published(revision):
    # A successful fetch by SHA alone is insufficient. A dangling remote
    # object may be garbage-collected, and a local clone may already have it.
    # A tip needs no object transfer. Verify older commits against the full
    # reachable history in a disposable bare repository.
    refs = git(CORE, "ls-remote", "--heads", "--tags", "origin")
    if any(line.split()[0] == revision for line in refs.splitlines()):
        return True
    with tempfile.TemporaryDirectory() as tmp:
        git(tmp, "init", "--quiet", "--bare")
        git(tmp, "fetch", "--quiet", "--no-tags", git(CORE, "remote", "get-url", "origin"),
            "+refs/heads/*:refs/remotes/origin/*", "+refs/tags/*:refs/tags/*")
        return subprocess.run(["git", "-C", tmp, "cat-file", "-e", revision + "^{commit}"],
                              stderr=subprocess.DEVNULL).returncode == 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("consumers", nargs="*", type=Path, help="application directories")
    parser.add_argument("--revision", default="HEAD")
    parser.add_argument("--publish", action="store_true",
                        help="After local validation, fast-forward origin/main before staging pins")
    parser.add_argument("--check", action="store_true", help="Validate all consumers without updating them")
    args = parser.parse_args()
    if args.publish and args.check:
        parser.error("--publish and --check are mutually exclusive")
    if args.consumers:
        consumers = args.consumers
    else:
        config = subprocess.run(["git", "-C", str(CORE), "config", "--local", "--get-all", "sui.consumer"],
                                text=True, capture_output=True)
        consumers = [Path(line) for line in config.stdout.splitlines()]
    if not consumers:
        parser.error("Pass application directories or configure sui.consumer in the library checkout.")
    revision = git(CORE, "rev-parse", "--verify", args.revision + "^{commit}")
    if args.publish and revision != git(CORE, "rev-parse", "--verify", "refs/heads/main"):
        parser.error("--publish can only publish the local main branch. Merge the revision first.")
    targets = []
    for consumer in consumers:
        app = consumer.resolve()
        if not app.is_dir():
            parser.error(f"Missing consumer {app}. Correct the local sui.consumer registration.")
        root = Path(git(app, "rev-parse", "--show-toplevel"))
        config = git(root, "config", "-f", ".gitmodules", "--get-regexp", r"^submodule\..*\.url$")
        matches = []
        for line in config.splitlines():
            key, url = line.split(maxsplit=1)
            # Existing consumers can still use the original repository name.
            repository = url.rstrip("/").removesuffix(".git").split("/")[-1]
            if repository not in {"Seiun-Core", "Sui-Study-Core"}:
                continue
            path = git(root, "config", "-f", ".gitmodules", "--get", key[:-3] + "path")
            if (root / path).is_relative_to(app):
                matches.append(root / path)
        if len(matches) != 1:
            parser.error(f"Expected one Seiun-Core submodule under {app}, found {len(matches)}")
        module = matches[0]
        if not (module / ".git").exists():
            parser.error(f"Initialize the submodule at {module} first")
        if git(module, "status", "--porcelain"):
            parser.error(f"Commit or stash local changes in {module} first")
        if git(module, "rev-parse", "--abbrev-ref", "HEAD") != "HEAD":
            parser.error(f"Switch {module} to a detached commit before updating")
        if any(entry[1] == module for entry in targets):
            parser.error(f"Duplicate consumer {module}")
        current = git(module, "rev-parse", "HEAD")
        relative = str(module.relative_to(root))
        if current != git(root, "rev-parse", ":" + relative):
            parser.error(f"Unstaged submodule checkout at {module}")
        # Validate against the candidate's own history. A pin missing from
        # that history is unsafe to advance, including a sibling-only commit.
        if subprocess.run(["git", "-C", str(CORE), "merge-base", "--is-ancestor",
                           current, revision], stderr=subprocess.DEVNULL).returncode:
            parser.error(f"{revision[:12]} would drop {current[:12]} from {module}. Merge before updating.")
        targets.append((root, module, relative, current))
    if args.publish:
        git(CORE, "push", "origin", revision + ":refs/heads/main")
    if not published(revision):
        parser.error(f"Publish {revision[:12]} to origin before staging app pins.")
    if args.check:
        return
    for _, module, _, current in targets:
        if current != revision:
            git(module, "fetch", "--no-tags", "--quiet", str(CORE), revision)
    changed = []
    try:
        for root, module, relative, current in targets:
            if current == revision:
                continue
            if current != git(root, "rev-parse", ":" + relative) or current != git(module, "rev-parse", "HEAD"):
                parser.error(f"Pin changed during validation in {module}")
            git(module, "checkout", "--quiet", "--detach", revision)
            changed.append((root, module, relative, current))
            git(root, "add", "--", relative)
            print(f"{revision[:12]}  {module}")
    except BaseException:
        for root, module, relative, current in reversed(changed):
            if git(module, "rev-parse", "HEAD") == revision:
                git(module, "checkout", "--quiet", "--detach", current)
            if git(root, "rev-parse", ":" + relative) == revision:
                git(root, "update-index", "--cacheinfo", "160000", current, relative)
        raise


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as error:
        raise SystemExit(f"Git failed during consumer update (exit {error.returncode}).") from None
