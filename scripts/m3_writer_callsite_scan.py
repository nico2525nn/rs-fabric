#!/usr/bin/env python3
"""List vanilla call sites of the block and time writers that the M3 guards must cover.

The scan reads the pinned Minecraft 1.20.1 intermediary server jar with javap and records each
invocation of a block-write, chunk-write, time-write or inventory-write method, together with
its caller class and method. It is evidence for the M3 writer coverage table, not a guard.

Usage:
  m3_writer_callsite_scan.py --jar server-intermediary.jar --javap javap --out callers.tsv
"""

from __future__ import annotations

import argparse
import collections
import csv
import re
import subprocess
import sys
import zipfile
from pathlib import Path

TARGET_METHODS = {
    "method_30092": "block write (World/ModifiableWorld 4-arg setBlockState)",
    "method_8652": "block write (ModifiableWorld 3-arg setBlockState)",
    "method_8501": "block write (World 2-arg setBlockState)",
    "method_12010": "chunk write (Chunk.setBlockState)",
    "method_12256": "section write (ChunkSection.setBlockState moved)",
    "method_16675": "section write (ChunkSection.setBlockState)",
    "method_8650": "block removal (removeBlock)",
    "method_8651": "block break (breakBlock)",
    "method_22352": "block break (breakBlock)",
    "method_30093": "block break (breakBlock)",
    "method_29199": "time write (ServerWorld.setTimeOfDay)",
    "method_29034": "time write (ServerWorldProperties.setTime)",
    "method_29035": "time write (ServerWorldProperties.setTimeOfDay)",
    "method_5447": "inventory write (Inventory.setStack)",
    "method_7394": "inventory write (PlayerInventory.insertStack)",
    "method_7367": "inventory write (PlayerInventory.insertStack slot)",
    "method_5434": "inventory write (Inventory.removeStack)",
}

# Invocations look like: `invokevirtual #12,  3  // InterfaceMethod net/minecraft/class_1.method_2:(...)`
# javap omits the owner for same-class calls, so the owner is optional.
INVOKE = re.compile(
    r"invoke\w+ +#\d+,? +(?:\d+ +)?// (?:Method|InterfaceMethod) (?:(net/minecraft/class_\d+)\.)?"
    r"(method_\d+):(\S+)"
)
CLASS_HEADER = re.compile(r"^(?:[a-z]+ )*(?:class|interface|enum) (\S+)")
METHOD_HEADER = re.compile(r"^  \S.*\);$")
BATCH = 400


def parse_javap_output(text: str, targets: dict[str, str]) -> collections.Counter[tuple[str, ...]]:
    """Return counts keyed by (label, owner, method, caller_class, caller_method)."""
    counts: collections.Counter[tuple[str, ...]] = collections.Counter()
    current_class = None
    current_method = None
    for line in text.splitlines():
        if line and not line.startswith(" "):
            header = CLASS_HEADER.match(line)
            if header:
                current_class = header.group(1)
            continue
        if METHOD_HEADER.match(line):
            current_method = line.strip()
            continue
        match = INVOKE.search(line)
        if match and match.group(2) in targets:
            owner = match.group(1) or (current_class or "").replace(".", "/")
            key = (targets[match.group(2)], owner.split("/")[-1], match.group(2),
                   current_class or "", (current_method or "")[:160])
            counts[key] += 1
    return counts


def scan(jar: Path, javap: Path) -> collections.Counter[tuple[str, ...]]:
    with zipfile.ZipFile(jar) as archive:
        classes = sorted(
            name[:-len(".class")].replace("/", ".")
            for name in archive.namelist()
            if name.startswith("net/minecraft/") and name.endswith(".class")
        )
    total: collections.Counter[tuple[str, ...]] = collections.Counter()
    for start in range(0, len(classes), BATCH):
        command = [str(javap), "-c", "-p", "-cp", str(jar), *classes[start:start + BATCH]]
        result = subprocess.run(command, capture_output=True, text=True, check=True)
        total.update(parse_javap_output(result.stdout, TARGET_METHODS))
    return total


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--javap", type=Path, default=Path("javap"))
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    counts = scan(args.jar, args.javap)
    with args.out.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.writer(handle, delimiter="\t", lineterminator="\n")
        writer.writerow(["label", "owner", "method", "caller_class", "caller_method", "count"])
        for key, count in sorted(counts.items()):
            writer.writerow([*key, count])
    print(f"wrote {len(counts)} distinct call-site rows to {args.out}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
