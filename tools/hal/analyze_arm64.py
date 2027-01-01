#!/usr/bin/env python3
# 反汇编 camera.qcom.so 中与「第三方相机 / SAT / 折叠态」相关的函数，
# 自动标注 BL 目标符号和 ADRP+ADD 引用的字符串。只读分析，不修改设备。
import sys, re
from elftools.elf.elffile import ELFFile
from capstone import Cs, CS_ARCH_ARM64, CS_MODE_LITTLE_ENDIAN

SO = sys.argv[1]
WANT = [s.lower() for s in (sys.argv[2:] or [
    "IsUnusableModeForThirdApp",
    "FindBestSensorModeForThirdPartyApp",
    "SetVivoAppSatControlInfo",
])]

f = open(SO, "rb")
elf = ELFFile(f)

# vaddr <-> offset
loads = [(s["p_vaddr"], s["p_offset"], s["p_filesz"]) for s in elf.iter_segments() if s["p_type"] == "PT_LOAD"]
def v2o(v):
    for va, off, sz in loads:
        if va <= v < va + sz:
            return off + (v - va)
    return None

def read_cstr(v, maxlen=200):
    o = v2o(v)
    if o is None: return None
    f.seek(o); b = f.read(maxlen)
    z = b.find(b"\x00")
    if z <= 0: return None
    try:
        t = b[:z].decode("utf-8")
    except Exception:
        return None
    if all(32 <= ord(c) < 127 or c in "\t" for c in t) and len(t) >= 3:
        return t
    return None

# symbols from .dynsym and .symtab
syms = {}
for secname in (".dynsym", ".symtab"):
    sec = elf.get_section_by_name(secname)
    if not sec: continue
    for s in sec.iter_symbols():
        if s["st_value"] and s["st_info"]["type"] in ("STT_FUNC", "STT_NOTYPE"):
            syms.setdefault(s["st_value"], s.name)

def nearest_sym(v):
    best = None
    for a, n in syms.items():
        if a <= v and (best is None or a > best[0]):
            best = (a, n)
    if best and v - best[0] < 0x4000:
        return best[1] + ("+0x%x" % (v - best[0]) if v != best[0] else "")
    return None

targets = []
for a, n in syms.items():
    nl = n.lower()
    if any(w in nl for w in WANT):
        targets.append((a, n))
targets = sorted(set(targets))
print("matched functions:")
for a, n in targets: print("  0x%x %s" % (a, n))

md = Cs(CS_ARCH_ARM64, CS_MODE_LITTLE_ENDIAN)
md.detail = True

# function end: next known symbol addr after start
addrs = sorted(syms)
import bisect
for idx, (a, n) in enumerate(targets):
    pos = bisect.bisect_right(addrs, a)
    end = addrs[pos] if pos < len(addrs) else a + 0x2000
    end = min(end, a + 0x3000)
    o = v2o(a)
    if o is None: continue
    f.seek(o); code = f.read(end - a)
    out = ["\n===== 0x%x %s =====" % (a, n)]
    pages = {}
    count = 0
    for ins in md.disasm(code, a):
        count += 1
        if count > 400:
            out.append("... truncated ..."); break
        ann = ""
        if ins.mnemonic == "adrp" and len(ins.operands) == 2:
            try:
                rd = ins.reg_name(ins.operands[0].reg)
                imm = ins.operands[1].imm
                pages[rd] = imm
            except Exception: pass
        elif ins.mnemonic == "add" and len(ins.operands) == 3:
            try:
                rd = ins.reg_name(ins.operands[0].reg)
                rn = ins.reg_name(ins.operands[1].reg)
                if rn in pages and ins.operands[2].type == 2:  # imm
                    tv = pages[rn] + ins.operands[2].imm
                    pages[rd] = tv
                    s = read_cstr(tv)
                    if s: ann = '  ; "%s"' % s
            except Exception: pass
        elif ins.mnemonic in ("bl", "b") and ins.operands and ins.operands[0].type == 1:
            t = ins.operands[0].imm
            nm = nearest_sym(t)
            if nm: ann = "  ; -> %s" % nm
        # adrp+ldr literal
        if ins.mnemonic in ("ldr",) and "[" in ins.op_str:
            m = re.search(r"\[(x\d+)(?:, #?(0x[0-9a-f]+|\d+))?\]", ins.op_str)
            if m and m.group(1) in pages:
                off = int(m.group(2), 0) if m.group(2) else 0
                tv = pages[m.group(1)] + off
                s = read_cstr(tv)
                if s: ann = '  ; str? "%s"' % s
        out.append("0x%x: %-8s %s%s" % (ins.address, ins.mnemonic, ins.op_str, ann))
    safe = re.sub(r"[^A-Za-z0-9_]", "_", n)[:80]
    path = "disasm_%s.txt" % safe
    open(path, "w", encoding="utf-8").write("\n".join(out))
    print("wrote", path, "(%d insns)" % count)
