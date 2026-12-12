#!/usr/bin/env python3
"""Build OpenWrt IPK packages for rpt-client-go and luci-app-rpt.

Examples:
    python build.py --list-arch
    python build.py                          # builds default presets (x86_64, aarch64_generic)
    python build.py --arch aarch64_cortex-a53
    python build.py --all                    # builds all preset OpenWrt architectures
    python build.py --luci-only              # builds only luci-app-rpt_<ver>_all.ipk
    python build.py --arch mipsel_24kc --bin /path/to/rpt-client-go
"""
import argparse
import os
import re
import shutil
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(HERE)
GO_DIR = os.path.join(REPO, "rpt-client-go")
POM_XML = os.path.join(REPO, "pom.xml")

if HERE not in sys.path:
    sys.path.insert(0, HERE)

from build_ipk import build as build_ipk_file, compile_po_to_lmo

ARCH_MAP = {
    "x86_64": {"goarch": "amd64", "desc": "x86 / x64 (PC, VM, soft routers)"},
    "aarch64_generic": {"goarch": "arm64", "desc": "ARM64 generic (RPi 4/5, NanoPi, RK3568/3588)"},
    "aarch64_cortex-a53": {"goarch": "arm64", "desc": "ARM64 Cortex-A53 (MT7981, MT7986, RPi 3)"},
    "aarch64_cortex-a72": {"goarch": "arm64", "desc": "ARM64 Cortex-A72 (RPi 4, Marvell CN9130)"},
    "arm_cortex-a7_neon-vfpv4": {"goarch": "arm", "goarm": "7", "desc": "ARMv7 Cortex-A7 (IPQ40xx, MT7623)"},
    "arm_cortex-a9": {"goarch": "arm", "goarm": "7", "desc": "ARMv7 Cortex-A9 (Marvell Armada, RPi 2)"},
    "mipsel_24kc": {"goarch": "mipsle", "gomips": "softfloat", "desc": "MIPS Little-Endian (MT7621, MT7628)"},
    "mips_24kc": {"goarch": "mips", "gomips": "softfloat", "desc": "MIPS Big-Endian (Atheros AR71xx/ath79)"},
}

DEFAULT_ARCHS = ["x86_64", "aarch64_generic"]
CERTS = ("ca.crt", "client.crt", "pkcs8_client.key")


def detect_version():
    if os.path.isfile(POM_XML):
        with open(POM_XML, "r", encoding="utf-8") as f:
            head = f.read(2048)
        m = re.search(r"<version>([^<]+)</version>", head)
        if m:
            ver = m.group(1).strip()
            if "-" in ver:
                return ver
            return ver + "-1"
    return "2.8.3-1"


def run(cmd, cwd=None, env=None):
    print("+", " ".join(cmd))
    subprocess.run(cmd, cwd=cwd, env=env, check=True)


def cross_compile(spec, out_bin):
    if not os.path.isdir(GO_DIR):
        sys.exit("rpt-client-go source not found at %s" % GO_DIR)
    env = dict(os.environ)
    env["GOOS"] = "linux"
    env["GOARCH"] = spec["goarch"]
    env["CGO_ENABLED"] = "0"
    if "goarm" in spec:
        env["GOARM"] = spec["goarm"]
    else:
        env.pop("GOARM", None)
    if "gomips" in spec:
        env["GOMIPS"] = spec["gomips"]
    else:
        env.pop("GOMIPS", None)

    os.makedirs(os.path.dirname(out_bin), exist_ok=True)
    run(["go", "build", "-ldflags=-s -w", "-o", out_bin, "."], cwd=GO_DIR, env=env)
    print("compiled -> %s (%d bytes)" % (out_bin, os.path.getsize(out_bin)))
    return out_bin


def prepare_staging(staging_dir):
    if os.path.isdir(staging_dir):
        shutil.rmtree(staging_dir)
    os.makedirs(staging_dir, exist_ok=True)


def stage_backend(staging_dir, bin_path):
    src_data = os.path.join(HERE, "data", "rpt-client-go")
    dst_data = os.path.join(staging_dir, "rpt-client-go")
    shutil.copytree(src_data, dst_data)

    bin_dst = os.path.join(dst_data, "usr", "bin", "rpt-client-go")
    os.makedirs(os.path.dirname(bin_dst), exist_ok=True)
    shutil.copy2(bin_path, bin_dst)

    cert_src_dir = os.path.join(GO_DIR, "conf")
    cert_dst_dir = os.path.join(dst_data, "etc", "rpt")
    os.makedirs(cert_dst_dir, exist_ok=True)
    for cert_name in CERTS:
        src = os.path.join(cert_src_dir, cert_name)
        if not os.path.isfile(src):
            sys.exit("sample cert not found: %s" % src)
        shutil.copy2(src, os.path.join(cert_dst_dir, cert_name))
    return dst_data


def stage_luci(staging_dir):
    src_data = os.path.join(HERE, "data", "luci-app-rpt")
    dst_data = os.path.join(staging_dir, "luci-app-rpt")
    shutil.copytree(src_data, dst_data)

    po_path = os.path.join(HERE, "po", "zh_Hans", "rpt.po")
    if os.path.isfile(po_path):
        lmo_path = os.path.join(dst_data, "usr", "lib", "lua", "luci", "i18n", "rpt.zh-cn.lmo")
        count = compile_po_to_lmo(po_path, lmo_path)
        print("compiled i18n (%d entries) -> %s" % (count, lmo_path))
    return dst_data


def parse_archs(raw_archs):
    if not raw_archs:
        return list(DEFAULT_ARCHS)
    result = []
    for item in raw_archs:
        for part in item.split(","):
            name = part.strip()
            if name and name not in result:
                result.append(name)
    return result


def print_arch_list():
    print("Supported OpenWrt target architectures:")
    for arch, spec in ARCH_MAP.items():
        extra = []
        if "goarm" in spec:
            extra.append("GOARM=" + spec["goarm"])
        if "gomips" in spec:
            extra.append("GOMIPS=" + spec["gomips"])
        go_target = "linux/%s%s" % (spec["goarch"], (" (" + ", ".join(extra) + ")") if extra else "")
        print("  %-26s %-26s %s" % (arch, go_target, spec["desc"]))


def main():
    parser = argparse.ArgumentParser(description="Build OpenWrt IPK packages for RPT.")
    parser.add_argument("--arch", action="append", help="OpenWrt target architecture (repeatable or comma-separated)")
    parser.add_argument("--all", action="store_true", help="Build all preset OpenWrt architectures")
    parser.add_argument("--list-arch", action="store_true", help="List supported OpenWrt architectures and exit")
    parser.add_argument("--bin", help="Path to a prebuilt Linux binary (requires single --arch)")
    parser.add_argument("--luci-only", action="store_true", help="Build only luci-app-rpt_<ver>_all.ipk")
    parser.add_argument("--version", default=detect_version(), help="IPK package version (default: auto from pom.xml)")
    parser.add_argument("--out", default=os.path.join(HERE, "out"), help="Output directory for .ipk files")
    args = parser.parse_args()

    if args.list_arch:
        print_arch_list()
        return

    staging_dir = os.path.join(HERE, "staging")
    out_dir = os.path.abspath(args.out)
    os.makedirs(out_dir, exist_ok=True)
    prepare_staging(staging_dir)

    built_files = []

    if not args.luci_only:
        if args.all:
            archs = list(ARCH_MAP.keys())
        else:
            archs = parse_archs(args.arch)

        if args.bin:
            if len(archs) != 1:
                sys.exit("--bin requires exactly one --arch (e.g. --arch aarch64_generic --bin /path/to/bin)")
            if not os.path.isfile(args.bin):
                sys.exit("prebuilt binary not found: %s" % args.bin)
        else:
            unknown = [a for a in archs if a not in ARCH_MAP]
            if unknown:
                sys.exit("unknown --arch: %s (run --list-arch to see presets)" % ", ".join(unknown))

        compiled_cache = {}
        bin_cache_dir = os.path.join(staging_dir, "_bins")
        os.makedirs(bin_cache_dir, exist_ok=True)

        for arch in archs:
            if args.bin:
                bin_path = args.bin
            else:
                spec = ARCH_MAP[arch]
                cache_key = (spec["goarch"], spec.get("goarm", ""), spec.get("gomips", ""))
                if cache_key not in compiled_cache:
                    cache_bin = os.path.join(
                        bin_cache_dir,
                        "rpt-client-go-%s" % "-".join([p for p in cache_key if p]),
                    )
                    cross_compile(spec, cache_bin)
                    compiled_cache[cache_key] = cache_bin
                bin_path = compiled_cache[cache_key]

            arch_stage = os.path.join(staging_dir, "arch_" + arch)
            prepare_staging(arch_stage)
            backend_root = stage_backend(arch_stage, bin_path)
            out_ipk = os.path.join(out_dir, "rpt-client-go_%s_%s.ipk" % (args.version, arch))
            build_ipk_file(
                backend_root,
                os.path.join(HERE, "ctl", "rpt-client-go"),
                out_ipk,
                control_overrides={"Version": args.version, "Architecture": arch},
            )
            built_files.append(out_ipk)

    luci_root = stage_luci(staging_dir)
    luci_ipk = os.path.join(out_dir, "luci-app-rpt_%s_all.ipk" % args.version)
    build_ipk_file(
        luci_root,
        os.path.join(HERE, "ctl", "luci-app-rpt"),
        luci_ipk,
        control_overrides={"Version": args.version, "Architecture": "all"},
    )
    built_files.append(luci_ipk)

    print("\nDone. Built %d package(s):" % len(built_files))
    for path in built_files:
        print("  %s" % path)


if __name__ == "__main__":
    main()
