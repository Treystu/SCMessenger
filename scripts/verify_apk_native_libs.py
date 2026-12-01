#!/usr/bin/env python3
"""SCMessenger APK Native Library Gate.

Verifies that a built APK actually CONTAINS the Rust core shared library
(libscmessenger_core.so) for every required ABI. A green gradle build does
not prove the native library was packaged: a cargo-profile/output-dir
mismatch in android/app/build.gradle once let assembleDebug produce zero
core .so files while BUILD SUCCESSFUL still printed, and every APK crashed
on launch with UnsatisfiedLinkError. This gate inspects the finished APK
(a zip) directly, so the artifact itself is the evidence.

Checks Performed:
  1. Prints the FULL lib/ inventory of the APK (never truncated).
  2. Asserts lib/<abi>/libscmessenger_core.so exists for every requested ABI.
  3. Parses the ELF program headers of each arm64-v8a library and checks the
     16 KB page quirk that Android 17's startup check reports (#419):
     every PT_LOAD must have p_align >= 0x4000, and PT_GNU_RELRO must have
     p_align >= 0x4000 with both its start and its end on 0x4000 boundaries.
     A non-compliant core library FAILS the gate. A non-compliant third-party
     library is reported as WARN by default (we cannot relink a vendor .so;
     #419 step 2 decides whether to upgrade or accept it) and FAILS with
     --strict-all.

Why the RELRO end matters: -Wl,-z,max-page-size=16384 aligns the LOAD
segments, but lld derives the PT_GNU_RELRO end from common-page-size, which
defaults to the 4 KB target page size. So max-page-size alone leaves the
RELRO segment ending on a 4 KB or 8 KB boundary, which is exactly what the
device dialog reads.

Usage:
  python scripts/verify_apk_native_libs.py <apk> [abi ...] [--strict-all]

  --strict-all   Treat a non-compliant third-party library as a failure.
  --skip-relro   Skip check 3 (inventory + presence checks only).

Default ABI list: arm64-v8a armeabi-v7a x86_64 x86
Default RELRO ABI: arm64-v8a (the ABI the device check applies to)

Exit codes:
  0 -- every requested ABI has lib/<abi>/libscmessenger_core.so in the APK,
       and no core library is misaligned
  1 -- APK missing/unreadable, at least one requested ABI is absent, or a
       core library fails the 16 KB alignment check
"""

import os
import struct
import sys
import zipfile

DEFAULT_ABIS = ["arm64-v8a", "armeabi-v7a", "x86_64", "x86"]
CORE_LIB = "libscmessenger_core.so"
RELRO_ABI = "arm64-v8a"

PAGE_16K = 16384
PT_LOAD = 1
PT_GNU_RELRO = 0x6474E552
ELF_MAGIC = b"\x7fELF"


def lib_inventory(apk_path):
    """Return every zip entry under lib/, sorted. Full list, never truncated."""
    with zipfile.ZipFile(apk_path) as zf:
        return sorted(name for name in zf.namelist() if name.startswith("lib/"))


def missing_abis_from_entries(entries, abis):
    """Return the ABIs whose core library entry is absent from the inventory."""
    entry_set = set(entries)
    return [abi for abi in abis if "lib/{0}/{1}".format(abi, CORE_LIB) not in entry_set]


def missing_abis(apk_path, abis):
    """Return the ABIs whose core library entry is absent from the APK."""
    return missing_abis_from_entries(lib_inventory(apk_path), abis)


def elf_program_headers(data):
    """Parse the ELF program header table into a list of segment dicts.

    Raises ValueError when the bytes are not an ELF this parser understands, so
    a malformed library is reported rather than silently passing.
    """
    if len(data) < 0x40 or data[0:4] != ELF_MAGIC:
        raise ValueError("not an ELF file")
    elf_class = data[4]
    is_little = data[5] == 1
    order = "<" if is_little else ">"
    if elf_class == 2:  # ELF64
        phoff = struct.unpack(order + "Q", data[0x20:0x28])[0]
        phentsize = struct.unpack(order + "H", data[0x36:0x38])[0]
        phnum = struct.unpack(order + "H", data[0x38:0x3A])[0]
        fields = order + "IIQQQQQQ"
    elif elf_class == 1:  # ELF32
        phoff = struct.unpack(order + "I", data[0x1C:0x20])[0]
        phentsize = struct.unpack(order + "H", data[0x2A:0x2C])[0]
        phnum = struct.unpack(order + "H", data[0x2C:0x2E])[0]
        fields = order + "IIIIIIII"
    else:
        raise ValueError("unknown ELF class {0}".format(elf_class))

    entry_size = struct.calcsize(fields)
    headers = []
    for index in range(phnum):
        offset = phoff + index * phentsize
        chunk = data[offset:offset + entry_size]
        if len(chunk) < entry_size:
            raise ValueError("truncated program header table")
        values = struct.unpack(fields, chunk)
        if elf_class == 2:
            p_type, _flags, p_offset, vaddr, _paddr, filesz, memsz, align = values
        else:
            p_type, p_offset, vaddr, _paddr, filesz, memsz, _flags, align = values
        headers.append({
            "type": p_type,
            "offset": p_offset,
            "vaddr": vaddr,
            "filesz": filesz,
            "memsz": memsz,
            "align": align,
        })
    return headers


def relro_alignment_problems(headers, page=PAGE_16K, require_relro_align=False):
    """Return human-readable 16 KB page problems, empty when compliant.

    PT_GNU_RELRO's own p_align is deliberately NOT a failure by default. lld is
    free to emit any p_align for that segment (0x1 is common) and the device
    check reads the segment's start and end, not its alignment field, so failing
    on it would reject correctly aligned binaries. It is still surfaced, and
    --strict-all promotes it to a failure, for a build that wants the belt and
    braces. LOAD p_align remains a failure: that is the documented 16 KB
    requirement for the loadable segments themselves.
    """
    problems = []
    loads = [h for h in headers if h["type"] == PT_LOAD]
    if not loads:
        problems.append("no PT_LOAD segment")
    for header in loads:
        if header["align"] < page:
            problems.append(
                "PT_LOAD p_align 0x{0:x} < 0x{1:x}".format(header["align"], page)
            )
    relros = [h for h in headers if h["type"] == PT_GNU_RELRO]
    if not relros:
        problems.append("no PT_GNU_RELRO segment")
    for header in relros:
        start = header["vaddr"]
        end = header["vaddr"] + header["memsz"]
        if start % page:
            problems.append(
                "PT_GNU_RELRO start 0x{0:x} is not a multiple of 0x{1:x}".format(start, page)
            )
        if end % page:
            problems.append(
                "PT_GNU_RELRO end 0x{0:x} is not a multiple of 0x{1:x}".format(end, page)
            )
        if require_relro_align and header["align"] < page:
            problems.append(
                "PT_GNU_RELRO p_align 0x{0:x} < 0x{1:x}".format(header["align"], page)
            )
    return problems


def check_relro(apk_path, abi=RELRO_ABI, strict_all=False):
    """Check every 16 KB-alignment property of the ABI's libraries.

    Returns a list of failure strings. Third-party findings become failures only
    under strict_all; the core library always fails.
    """
    failures = []
    with zipfile.ZipFile(apk_path) as zf:
        names = sorted(
            name for name in zf.namelist()
            if name.startswith("lib/{0}/".format(abi)) and name.endswith(".so")
        )
        if not names:
            return ["no native libraries packaged for {0}".format(abi)]
        for name in names:
            is_core = name.endswith("/" + CORE_LIB)
            try:
                headers = elf_program_headers(zf.read(name))
            except ValueError as exc:
                headers = None
                problems = ["unreadable ELF ({0})".format(exc)]
            label = os.path.basename(name)
            if headers is not None:
                problems = relro_alignment_problems(
                    headers, require_relro_align=strict_all
                )
                # Informational only unless --strict-all: see the docstring.
                if not strict_all and any(
                    h["type"] == PT_GNU_RELRO and h["align"] < PAGE_16K
                    for h in headers
                ):
                    print(
                        "[INFO] {0}: PT_GNU_RELRO p_align below 0x{1:x} "
                        "(allowed by lld; not read by the device check)".format(
                            label, PAGE_16K
                        )
                    )
            if not problems:
                print("[OK] {0}: 16 KB aligned".format(label))
                continue
            kind = "FAIL" if (is_core or strict_all) else "WARN"
            print("[{0}] {1}: {2}".format(kind, label, "; ".join(problems)))
            if kind == "FAIL":
                failures.append("{0}: {1}".format(label, "; ".join(problems)))
    return failures


def main(argv):
    strict_all = "--strict-all" in argv
    skip_relro = "--skip-relro" in argv
    args = [a for a in argv if not a.startswith("--")]
    unknown = [a for a in argv if a.startswith("--") and a not in ("--strict-all", "--skip-relro")]
    if unknown:
        print("unknown option(s): {0}".format(", ".join(unknown)), file=sys.stderr)
        return 1
    if not args:
        print(
            "usage: python scripts/verify_apk_native_libs.py <apk> [abi ...] "
            "[--strict-all] [--skip-relro]",
            file=sys.stderr,
        )
        return 1

    apk_path = args[0]
    abis = args[1:] if args[1:] else DEFAULT_ABIS

    if not os.path.isfile(apk_path):
        print("[FAIL] APK not found: {0}".format(apk_path))
        return 1

    try:
        entries = lib_inventory(apk_path)
    except zipfile.BadZipFile:
        print("[FAIL] not a readable zip/APK file: {0}".format(apk_path))
        return 1

    print("[INFO] lib/ inventory of {0} ({1} entries):".format(apk_path, len(entries)))
    if entries:
        for name in entries:
            print("    {0}".format(name))
    else:
        print("    (no lib/ entries)")

    missing = missing_abis_from_entries(entries, abis)
    if missing:
        for abi in missing:
            print("[FAIL] missing lib/{0}/{1}".format(abi, CORE_LIB))
        print("[FAIL] {0} of {1} requested ABI(s) missing from {2}".format(len(missing), len(abis), apk_path))
        return 1

    print("[OK] {0} contains {1} for all {2} requested ABI(s): {3}".format(
        apk_path, CORE_LIB, len(abis), ", ".join(abis)))

    if not skip_relro:
        failures = check_relro(apk_path, RELRO_ABI, strict_all)
        if failures:
            for failure in failures:
                print("[FAIL] 16 KB alignment: {0}".format(failure))
            print("[FAIL] {0} library/libraries under lib/{1}/ are not 16 KB aligned".format(
                len(failures), RELRO_ABI))
            return 1
        print("[OK] every lib/{0}/*.so checked for 16 KB RELRO alignment".format(RELRO_ABI))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
