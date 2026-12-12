#!/usr/bin/env python3
"""Assemble an OpenWrt .ipk from a data root + control dir, plus pure-Python po2lmo.

OpenWrt opkg .ipk format (matching OpenWrt's scripts/ipkg-build):
  gzipped outer tar containing:
    ./debian-binary   -> "2.0\n"
    ./control.tar.gz  -> ./control ./conffiles ./preinst ./postinst ./prerm ./postrm
    ./data.tar.gz     -> ./<files under data_root>

Usage:
  python build_ipk.py <data_root> <control_dir> <out.ipk>
"""
import gzip
import io
import os
import re
import struct
import sys
import tarfile
import time

CONTROL_ORDER = ["control", "conffiles", "preinst", "postinst", "prerm", "postrm"]
MAINTAINER_SCRIPTS = {"preinst", "postinst", "prerm", "postrm"}
BINARY_EXTS = {".lmo", ".so", ".a", ".o", ".png", ".jpg", ".gif", ".ico", ".gz", ".ipk"}


def _is_executable(rel_path):
    base = os.path.basename(rel_path)
    return (
        rel_path.startswith("usr/bin/")
        or rel_path.startswith("usr/sbin/")
        or rel_path.startswith("etc/init.d/")
        or (rel_path.startswith("usr/lib/rpt/") and base.endswith(".sh"))
    )


def _file_mode(rel_path):
    if _is_executable(rel_path):
        return 0o755
    if rel_path == "etc/rpt/pkcs8_client.key":
        return 0o600
    return 0o644


def _is_binary(rel_path, data):
    _, ext = os.path.splitext(rel_path)
    if ext.lower() in BINARY_EXTS:
        return True
    if os.path.basename(rel_path) == "rpt-client-go":
        return True
    return b"\x00" in data


def _normalize_lf(rel_path, data):
    if _is_binary(rel_path, data):
        return data
    return data.replace(b"\r\n", b"\n")


def _stamp(ti, mode):
    ti.uid = 0
    ti.gid = 0
    ti.uname = "root"
    ti.gname = "root"
    ti.mtime = int(time.time())
    ti.mode = mode
    return ti


def compute_installed_size_kib(data_root):
    total = 0
    for root, _, files in os.walk(data_root):
        for f in files:
            total += os.path.getsize(os.path.join(root, f))
    return (total + 1023) // 1024


def render_control_bytes(control_path, overrides=None, installed_size_kib=None):
    with open(control_path, "rb") as f:
        text = f.read().replace(b"\r\n", b"\n").decode("utf-8")

    lines = text.splitlines()
    out_lines = []
    seen = set()
    overrides = dict(overrides or {})
    if installed_size_kib is not None and "Installed-Size" not in overrides:
        overrides["Installed-Size"] = str(installed_size_kib)

    desc_idx = None
    for line in lines:
        if line.startswith("Description:"):
            desc_idx = len(out_lines)
            out_lines.append(line)
            continue
        if desc_idx is not None and line.startswith(" "):
            out_lines.append(line)
            continue
        if ":" in line:
            key = line.split(":", 1)[0].strip()
            if key in overrides:
                val = overrides[key]
                out_lines.append("%s: %s" % (key, val) if val != "" else "%s:" % key)
                seen.add(key)
                continue
        out_lines.append(line)

    missing = [
        "%s: %s" % (k, v)
        for k, v in overrides.items()
        if k not in seen and v != ""
    ]
    if missing:
        insert_at = desc_idx if desc_idx is not None else len(out_lines)
        out_lines = out_lines[:insert_at] + missing + out_lines[insert_at:]

    rendered = "\n".join(out_lines).rstrip("\n") + "\n"
    return rendered.encode("utf-8")


def make_control_tar(control_dir, overrides=None, installed_size_kib=None):
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz", format=tarfile.USTAR_FORMAT) as tf:
        for fn in CONTROL_ORDER:
            p = os.path.join(control_dir, fn)
            if os.path.isfile(p):
                mode = 0o755 if fn in MAINTAINER_SCRIPTS else 0o644
                if fn == "control":
                    data = render_control_bytes(p, overrides=overrides, installed_size_kib=installed_size_kib)
                else:
                    with open(p, "rb") as f:
                        data = f.read().replace(b"\r\n", b"\n")
                ti = tarfile.TarInfo("./" + fn)
                ti.size = len(data)
                _stamp(ti, mode)
                tf.addfile(ti, io.BytesIO(data))
    return buf.getvalue()


def make_data_tar(data_root):
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz", format=tarfile.USTAR_FORMAT) as tf:
        for root, dirs, files in os.walk(data_root):
            dirs.sort()
            for d in dirs:
                full = os.path.join(root, d)
                rel = os.path.relpath(full, data_root).replace("\\", "/")
                ti = tarfile.TarInfo("./" + rel + "/")
                ti.type = tarfile.DIRTYPE
                _stamp(ti, 0o755)
                tf.addfile(ti)
            for f in sorted(files):
                full = os.path.join(root, f)
                rel = os.path.relpath(full, data_root).replace("\\", "/")
                mode = _file_mode(rel)
                with open(full, "rb") as fh:
                    data = _normalize_lf(rel, fh.read())
                ti = tarfile.TarInfo("./" + rel)
                ti.size = len(data)
                _stamp(ti, mode)
                tf.addfile(ti, io.BytesIO(data))
    return buf.getvalue()


def make_outer_tar(members):
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w", format=tarfile.USTAR_FORMAT) as tf:
        for name, data, mode in members:
            ti = tarfile.TarInfo("./" + name)
            ti.size = len(data)
            _stamp(ti, mode)
            tf.addfile(ti, io.BytesIO(data))
    return buf.getvalue()


def build(data_root, control_dir, out_ipk, control_overrides=None):
    out_ipk = os.path.abspath(out_ipk)
    os.makedirs(os.path.dirname(out_ipk) or ".", exist_ok=True)
    installed_kib = compute_installed_size_kib(data_root)
    outer = make_outer_tar([
        ("debian-binary", b"2.0\n", 0o644),
        ("control.tar.gz", make_control_tar(control_dir, overrides=control_overrides, installed_size_kib=installed_kib), 0o644),
        ("data.tar.gz", make_data_tar(data_root), 0o644),
    ])
    with open(out_ipk, "wb") as f:
        with gzip.GzipFile(fileobj=f, mode="wb", mtime=0) as g:
            g.write(outer)
    print("built %s (%d bytes)" % (out_ipk, os.path.getsize(out_ipk)))


# ---- Pure-Python GNU .po -> OpenWrt LuCI .lmo compiler ----

def sfh_hash(data):
    """Paul Hsieh SuperFastHash matching OpenWrt's lmo_hash.c."""
    length = len(data)
    if length <= 0:
        return 0
    h = length & 0xFFFFFFFF
    rem = length & 3
    n = length >> 2
    idx = 0

    for _ in range(n):
        lo = data[idx] | (data[idx + 1] << 8)
        hi = data[idx + 2] | (data[idx + 3] << 8)
        h = (h + lo) & 0xFFFFFFFF
        tmp = (((hi << 11) & 0xFFFFFFFF) ^ h) & 0xFFFFFFFF
        h = (((h << 16) & 0xFFFFFFFF) ^ tmp) & 0xFFFFFFFF
        h = (h + (h >> 11)) & 0xFFFFFFFF
        idx += 4

    def s8(b):
        return b - 256 if b >= 128 else b

    if rem == 3:
        lo = data[idx] | (data[idx + 1] << 8)
        h = (h + lo) & 0xFFFFFFFF
        h ^= (h << 16) & 0xFFFFFFFF
        h ^= (s8(data[idx + 2]) << 18) & 0xFFFFFFFF
        h = (h + (h >> 11)) & 0xFFFFFFFF
    elif rem == 2:
        lo = data[idx] | (data[idx + 1] << 8)
        h = (h + lo) & 0xFFFFFFFF
        h ^= (h << 11) & 0xFFFFFFFF
        h = (h + (h >> 17)) & 0xFFFFFFFF
    elif rem == 1:
        h = (h + s8(data[idx])) & 0xFFFFFFFF
        h ^= (h << 10) & 0xFFFFFFFF
        h = (h + (h >> 1)) & 0xFFFFFFFF

    h ^= (h << 3) & 0xFFFFFFFF
    h = (h + (h >> 5)) & 0xFFFFFFFF
    h ^= (h << 4) & 0xFFFFFFFF
    h = (h + (h >> 17)) & 0xFFFFFFFF
    h ^= (h << 25) & 0xFFFFFFFF
    h = (h + (h >> 6)) & 0xFFFFFFFF
    return h & 0xFFFFFFFF


def _unescape_po(s):
    out = []
    i = 0
    while i < len(s):
        ch = s[i]
        if ch == "\\" and i + 1 < len(s):
            nxt = s[i + 1]
            if nxt == "n":
                out.append("\n")
            elif nxt == "t":
                out.append("\t")
            elif nxt == "r":
                out.append("\r")
            elif nxt == '"':
                out.append('"')
            elif nxt == "\\":
                out.append("\\")
            else:
                out.append(nxt)
            i += 2
        else:
            out.append(ch)
            i += 1
    return "".join(out)


def parse_po(po_path):
    entries = []
    cur_msgid = None
    cur_msgstr = None
    state = None

    def flush():
        if cur_msgid is not None and cur_msgstr is not None:
            if cur_msgid != "" and cur_msgstr != "":
                entries.append((cur_msgid, cur_msgstr))

    str_re = re.compile(r'^"(.*)"$')
    with open(po_path, "r", encoding="utf-8") as f:
        for raw_line in f:
            line = raw_line.strip()
            if not line or line.startswith("#"):
                continue
            if line.startswith("msgid "):
                flush()
                m = str_re.match(line[6:].strip())
                cur_msgid = _unescape_po(m.group(1)) if m else ""
                cur_msgstr = None
                state = "msgid"
            elif line.startswith("msgstr "):
                m = str_re.match(line[7:].strip())
                cur_msgstr = _unescape_po(m.group(1)) if m else ""
                state = "msgstr"
            else:
                m = str_re.match(line)
                if m:
                    part = _unescape_po(m.group(1))
                    if state == "msgid" and cur_msgid is not None:
                        cur_msgid += part
                    elif state == "msgstr" and cur_msgstr is not None:
                        cur_msgstr += part
    flush()
    return entries


def compile_po_to_lmo(po_path, lmo_path):
    pairs = parse_po(po_path)
    payload = bytearray()
    index = []
    seen_keys = set()

    for msgid, msgstr in pairs:
        k_bytes = msgid.encode("utf-8")
        v_bytes = msgstr.encode("utf-8")
        key_id = sfh_hash(k_bytes)
        if key_id in seen_keys:
            raise ValueError("LMO key hash collision for msgid %r" % msgid)
        seen_keys.add(key_id)
        val_id = sfh_hash(v_bytes)
        offset = len(payload)
        length = len(v_bytes)
        payload.extend(v_bytes)
        pad = (4 - (length % 4)) % 4
        if pad:
            payload.extend(b"\x00" * pad)
        index.append((key_id, val_id, offset, length))

    index.sort(key=lambda item: item[0])
    table_offset = len(payload)

    os.makedirs(os.path.dirname(os.path.abspath(lmo_path)), exist_ok=True)
    with open(lmo_path, "wb") as f:
        f.write(payload)
        for key_id, val_id, offset, length in index:
            f.write(struct.pack(">IIII", key_id, val_id, offset, length))
        f.write(struct.pack(">I", table_offset))
    return len(index)


if __name__ == "__main__":
    if len(sys.argv) != 4:
        print("usage: build_ipk.py <data_root> <control_dir> <out.ipk>")
        sys.exit(2)
    build(sys.argv[1], sys.argv[2], sys.argv[3])
