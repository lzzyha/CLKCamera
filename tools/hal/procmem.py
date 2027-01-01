#!/usr/bin/env python3
"""通过 adb + su 读/写目标进程内存中的库全局变量。

用法:
  python tools/hal/procmem.py read  <pid> <lib_substr> <elf_offset> [nbytes]
  python tools/hal/procmem.py write <pid> <lib_substr> <elf_offset> <hexbytes>
  python tools/hal/procmem.py maps  <pid> <lib_substr>

原理: /proc/<pid>/maps 找到该 so 的最低映射基址(ELF vaddr 0),
      目标地址 = base + elf_offset。用 dd 读, printf|dd 写。
"""
import os
import re
import subprocess
import sys

ADB = r"D:\01_Doubao\RemoteCamera\_toolchain\android-sdk\platform-tools\adb.exe"


def su(cmd):
    env = dict(os.environ, MSYS_NO_PATHCONV="1")
    r = subprocess.run([ADB, "shell", "su -c '%s'" % cmd],
                       capture_output=True, text=True, env=env,
                       encoding="utf-8", errors="replace")
    return r.stdout.strip()


def base(pid, lib):
    out = su("cat /proc/%s/maps" % pid)
    best = None
    for line in out.splitlines():
        if lib in line:
            a = int(line.split("-")[0], 16)
            if best is None or a < best:
                best = a
    return best


def read(pid, lib, off, n=4):
    b = base(pid, lib)
    if b is None:
        raise SystemExit("lib %s not mapped in pid %s" % (lib, pid))
    addr = b + off
    out = su("dd if=/proc/%s/mem bs=1 skip=%d count=%d 2>/dev/null | od -An -tx1" % (pid, addr, n))
    print("base=0x%x addr=0x%x" % (b, addr))
    print("bytes:", " ".join(out.split()))
    return out


def write(pid, lib, off, hexbytes):
    b = base(pid, lib)
    if b is None:
        raise SystemExit("lib %s not mapped in pid %s" % (lib, pid))
    addr = b + off
    bs = bytes.fromhex(hexbytes.replace(" ", ""))
    octal = "".join("\\%03o" % c for c in bs)
    cmd = ("printf '%s' | dd of=/proc/%s/mem bs=1 seek=%d conv=notrunc 2>&1" % (octal, pid, addr))
    print("base=0x%x addr=0x%x write=%s" % (b, addr, bs.hex()))
    print(su(cmd))
    read(pid, lib, off, len(bs))


if __name__ == "__main__":
    a = sys.argv[1]
    if a == "maps":
        b = base(sys.argv[2], sys.argv[3])
        print("base=0x%x" % b if b else "not mapped")
    elif a == "read":
        read(sys.argv[2], sys.argv[3], int(sys.argv[4], 0),
             int(sys.argv[5]) if len(sys.argv) > 5 else 4)
    elif a == "write":
        write(sys.argv[2], sys.argv[3], int(sys.argv[4], 0), sys.argv[5])
