#!/usr/bin/env python3
"""Point daemon/ at a newer honk commit and carry over everything honk's own build needs.

usage: bump-honk.py <honk checkout at the new commit>

- honk-core / honk-outbound rev -> the checkout's HEAD
- [patch.*] tables -> copied from honk's root Cargo.toml (git deps don't inherit a workspace's patches);
  a `path = "..."` patch becomes a git dep on honk at the same rev
- [profile.release.package.*] -> honk's, minus crates the daemon doesn't build
- rusqlite version and rust-toolchain channel -> honk's
"""
import re, subprocess, sys, tomllib
from pathlib import Path

HONK_GIT = "https://github.com/Glassyiris/honk"
up = Path(sys.argv[1])
cargo = Path("daemon/Cargo.toml")
tc = Path("daemon/rust-toolchain.toml")

def git(*a):
    return subprocess.check_output(["git", "-C", str(up), *a], text=True).strip()

rev = git("rev-parse", "HEAD")
date = git("log", "-1", "--format=%cs")
subj = git("log", "-1", "--format=%s")
upc = tomllib.loads((up / "Cargo.toml").read_text())

def val(v):
    if isinstance(v, bool): return "true" if v else "false"
    if isinstance(v, (int, float)): return str(v)
    if isinstance(v, str): return '"' + v.replace("\\", "\\\\").replace('"', '\\"') + '"'
    if isinstance(v, list): return "[" + ", ".join(val(x) for x in v) + "]"
    if isinstance(v, dict): return "{ " + ", ".join(f"{k} = {val(x)}" for k, x in v.items()) + " }"
    raise TypeError(v)

text = cargo.read_text()
text = re.sub(r'(honk-(?:core|outbound) = \{ git = "[^"]+", rev = ")[0-9a-f]{40}', rf"\g<1>{rev}", text)
text = re.sub(r"^# Glassyiris/honk main \(.*$", f"# Glassyiris/honk main ({date}, {subj}). Features: embedded (native API + socket protect) and rprx.", text, count=1, flags=re.M)

# rusqlite must match honk's (one bundled SQLite per binary)
rq = upc.get("workspace", {}).get("dependencies", {}).get("rusqlite")
rqv = rq.get("version") if isinstance(rq, dict) else rq
if rqv:
    text = re.sub(r'^(rusqlite = \{ version = ")[^"]+', rf"\g<1>{rqv}", text, flags=re.M)

# drop our generated tail (profiles + patches) and rebuild it from upstream
head = text.split("\n[profile.release]")[0].rstrip() + "\n"
out = [head, "\n[profile.release]\nopt-level = \"s\"\nlto = \"fat\"\ncodegen-units = 1\nstrip = true\npanic = \"abort\"\n"]
skip = {"honk-xsk"}  # Linux AF_XDP, not built for Android
for name, spec in upc.get("profile", {}).get("release", {}).get("package", {}).items():
    if name in skip: continue
    out.append(f"[profile.release.package.{name}]\n" + "".join(f"{k} = {val(v)}\n" for k, v in spec.items()))
for reg, entries in upc.get("patch", {}).items():
    sec = f"# Copied from honk's workspace (git deps don't carry its [patch]).\n[patch.{val(reg) if '/' in reg else reg}]\n"
    for name, spec in entries.items():
        if isinstance(spec, dict) and "path" in spec:
            spec = {k: v for k, v in spec.items() if k != "path"}
            spec = {"git": HONK_GIT, "rev": rev, **spec}
        sec += f"{name} = {val(spec)}\n"
    out.append(sec)
cargo.write_text("\n".join(s.rstrip("\n") + "\n" for s in out))

ch = tomllib.loads((up / "rust-toolchain.toml").read_text())["toolchain"]["channel"]
tc.write_text(re.sub(r'^channel = ".*"$', f'channel = "{ch}"', tc.read_text(), flags=re.M))
print(f"honk -> {rev[:12]} ({date}) toolchain {ch}")
