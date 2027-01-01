#!/usr/bin/env python3
"""MX Alpha upstream checker / safe sync helper.

Usage:
  python tools/sync_upstream.py                 # fetch and report only
  python tools/sync_upstream.py --apply         # apply manager UI upstream diff + safe Alpha update
  python tools/sync_upstream.py --apply --build # apply then run Gradle assembleDebug

Default layout expects sibling repos next to the MXAlpha repo:
  <workspace>/MiuixMagiskManager  (this repo)
  <workspace>/KernelSU            (tiann/KernelSU clone)
  <workspace>/Magisk-Alpha        (vvb2060/Magisk clone)
Override paths with --kernelsu / --alpha / --manager.

Safety rules:
  - Never force-push and never rewrite history.
  - Manager update is applied as a binary-safe patch from the old tracked
    KernelSU commit to the new one, restricted to the `manager/` directory.
  - Alpha update uses stash -> fast-forward -> re-apply local identity patch ->
    stash pop. Any conflict aborts with instructions and does not overwrite state.
  - After applying, review `git diff` and run device tests before committing.
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]
DEFAULT_WORKSPACE = REPO_ROOT.parent
DEFAULT_STATE = REPO_ROOT / "tools" / "upstream_state.json"
DEFAULT_ALPHA_PATCH = REPO_ROOT / "patches" / "alpha-manager-identity.patch"


def run(cmd, cwd=None, input_text=None, check=True):
    proc = subprocess.run(
        cmd,
        cwd=str(cwd) if cwd else None,
        input=input_text,
        text=True,
        encoding="utf-8",
        errors="replace",
        capture_output=True,
    )
    if check and proc.returncode != 0:
        raise RuntimeError(
            "Command failed (%s): %s\n%s\n%s"
            % (proc.returncode, " ".join(cmd), proc.stdout[-4000:], proc.stderr[-4000:])
        )
    return proc


def git(repo: Path, *args, check=True, input_text=None):
    return run(["git", "-C", str(repo), *args], input_text=input_text, check=check)


def rev(repo: Path, ref: str) -> str:
    return git(repo, "rev-parse", ref).stdout.strip()


def fetch(repo: Path, remote: str, branch: str) -> str:
    # Windows: OpenSSL backend avoids schannel SEC_E_NO_CREDENTIALS in some sandboxes.
    # Linux CI runners may only ship gnutls, so only pass the override on Windows.
    args = ["fetch", "--no-tags", remote, branch]
    if sys.platform == "win32":
        args = ["-c", "http.sslBackend=openssl"] + args
    git(repo, *args)
    return rev(repo, "FETCH_HEAD")


def is_clean(repo: Path) -> bool:
    return not git(repo, "status", "--porcelain").stdout.strip()


def sync_manager(manager: Path, ksu: Path, old: str, new: str, apply: bool) -> str:
    if old == new:
        print(f"[manager] up-to-date: KernelSU {new[:12]}")
        return new
    print(f"[manager] KernelSU {old[:12]} -> {new[:12]}")
    names = git(ksu, "diff", "--name-only", old, new, "--", "manager/").stdout.splitlines()
    print(f"[manager] upstream manager/ changes ({len(names)} files):")
    for n in names[:80]:
        print("  " + n)
    if len(names) > 80:
        print(f"  ... ({len(names) - 80} more)")
    if not apply:
        print("[manager] check-only; run with --apply to merge these changes")
        return old
    if not is_clean(manager):
        raise RuntimeError(
            "[manager] working tree is not clean; commit/stash local changes before --apply"
        )
    diff = git(ksu, "diff", "--binary", "--full-index", old, new, "--", "manager/").stdout
    if not diff.strip():
        print("[manager] no textual/binary diff to apply")
        return new
    # a/manager/<file> -> <file>, b/manager/<file> -> <file>
    check = git(manager, "apply", "--check", "--binary", "-p2", check=False, input_text=diff)
    if check.returncode != 0:
        print(check.stderr)
        raise RuntimeError("[manager] upstream patch does not apply cleanly; state not updated")
    git(manager, "apply", "--binary", "-p2", input_text=diff)
    print("[manager] applied upstream diff (uncommitted). Review with: git diff")
    return new


def sync_alpha(alpha: Path, patch_file: Path, old: str, new: str, apply: bool) -> str:
    if old == new:
        print(f"[alpha] up-to-date: vvb2060/Magisk {new[:12]}")
        return new
    print(f"[alpha] vvb2060/Magisk {old[:12]} -> {new[:12]}")
    if apply:
        print("[alpha] WARNING: upstream moved; local identity patch may need conflict resolution.")
    if not apply:
        print("[alpha] check-only; run with --apply to fast-forward and re-apply local patch")
        return old
    if not patch_file.is_file():
        raise RuntimeError(f"[alpha] local patch file missing: {patch_file}")
    stashed = False
    dirty = not is_clean(alpha)
    if dirty:
        git(alpha, "stash", "push", "-u", "-m", "mx-alpha-upstream-sync")
        stashed = True
    try:
        git(alpha, "merge", "--ff-only", new)
        # After stash, working tree is at old upstream; re-apply only our identity patch.
        chk = git(alpha, "apply", "--check", "--3way", str(patch_file), check=False)
        if chk.returncode != 0:
            raise RuntimeError(
                "[alpha] identity patch conflicts with new upstream. "
                "Resolve manually in Magisk-Alpha, then update patches/alpha-manager-identity.patch.\n"
                + chk.stderr
            )
        git(alpha, "apply", "--3way", str(patch_file))
        print("[alpha] fast-forwarded and re-applied identity patch")
    except Exception:
        # Try to leave repo at the old commit if fast-forward did not complete.
        if rev(alpha, "HEAD") != old:
            git(alpha, "reset", "--hard", old, check=False)
        if stashed:
            git(alpha, "stash", "pop", check=False)
        raise
    if stashed:
        pop = git(alpha, "stash", "pop", check=False)
        if pop.returncode != 0:
            raise RuntimeError(
                "[alpha] local stash pop had conflicts; resolve them manually. "
                "Your changes are still in git stash.\n" + pop.stderr
            )
    print("[alpha] source synced. Rebuild native/out and refresh APK assets/jniLibs before release.")
    return new


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--apply", action="store_true", help="apply updates (default: check only)")
    ap.add_argument("--build", action="store_true", help="run Gradle assembleDebug after apply")
    ap.add_argument("--workspace", default=str(DEFAULT_WORKSPACE))
    ap.add_argument("--manager", default=str(REPO_ROOT))
    ap.add_argument("--kernelsu", default=None)
    ap.add_argument("--alpha", default=None)
    ap.add_argument("--state", default=str(DEFAULT_STATE))
    ap.add_argument("--alpha-patch", default=str(DEFAULT_ALPHA_PATCH))
    args = ap.parse_args()
    workspace = Path(args.workspace)
    manager = Path(args.manager)
    ksu = Path(args.kernelsu) if args.kernelsu else workspace / "KernelSU"
    alpha = Path(args.alpha) if args.alpha else workspace / "Magisk-Alpha"
    state_path = Path(args.state)
    state = json.loads(state_path.read_text(encoding="utf-8"))

    for p, label in [(manager, "manager"), (ksu, "KernelSU"), (alpha, "Magisk-Alpha")]:
        if not (p / ".git").exists():
            print(f"error: {label} is not a git repo: {p}", file=sys.stderr)
            return 2

    old_ksu = state["kernelsu"]["commit"]
    old_alpha = state["magisk_alpha"]["commit"]
    new_ksu = fetch(ksu, "origin", state["kernelsu"].get("ref", "main"))
    new_alpha = fetch(alpha, "origin", state["magisk_alpha"].get("ref", "master"))
    print(f"tracked KernelSU={old_ksu[:12]} upstream={new_ksu[:12]}")
    print(f"tracked Alpha   ={old_alpha[:12]} upstream={new_alpha[:12]}")

    applied_ksu = sync_manager(manager, ksu, old_ksu, new_ksu, args.apply)
    applied_alpha = sync_alpha(alpha, Path(args.alpha_patch), old_alpha, new_alpha, args.apply)

    if args.apply:
        if applied_ksu != old_ksu:
            state["kernelsu"]["commit"] = applied_ksu
        if applied_alpha != old_alpha:
            state["magisk_alpha"]["commit"] = applied_alpha
        state_path.write_text(json.dumps(state, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        print(f"[state] updated {state_path}")
        if args.build:
            gradlew = manager / ("gradlew.bat" if os.name == "nt" else "gradlew")
            proc = subprocess.run([str(gradlew), ":app:assembleDebug", "--console=plain"], cwd=str(manager))
            if proc.returncode != 0:
                print("error: Gradle build failed", file=sys.stderr)
                return proc.returncode
            print("[build] assembleDebug succeeded")
    else:
        changed = old_ksu != new_ksu or old_alpha != new_alpha
        print("STATUS: UPDATE_AVAILABLE" if changed else "STATUS: UP_TO_DATE")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except RuntimeError as e:
        print("ERROR: " + str(e), file=sys.stderr)
        raise SystemExit(1)
