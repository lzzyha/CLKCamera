#!/usr/bin/env python3
# 按地址反汇编 com.qti.chi.override.so，标注字符串与 BL 符号。
import sys, bisect, re
from elftools.elf.elffile import ELFFile
from capstone import Cs, CS_ARCH_ARM64

SO, ADDR, LEN = sys.argv[1], int(sys.argv[2], 0), int(sys.argv[3], 0)
f = open(SO, "rb"); elf = ELFFile(f)
loads = [(s["p_vaddr"], s["p_offset"], s["p_filesz"]) for s in elf.iter_segments() if s["p_type"] == "PT_LOAD"]
def v2o(v):
    for va, off, sz in loads:
        if va <= v < va + sz: return off + v - va
def cstr(v, n=200):
    o = v2o(v)
    if o is None: return None
    f.seek(o); b = f.read(n); z = b.find(b"\0")
    if 3 <= z <= n:
        try: t = b[:z].decode()
        except Exception: return None
        return t if all(31 < ord(c) < 127 for c in t) else None
syms = {}
for sn in (".dynsym", ".symtab"):
    s = elf.get_section_by_name(sn)
    if s:
        for x in s.iter_symbols():
            if x["st_value"]: syms.setdefault(x["st_value"], x.name)
addrs = sorted(syms)
def near(v):
    i = bisect.bisect_right(addrs, v) - 1
    if i >= 0 and v - addrs[i] < 0x6000:
        a = addrs[i]; return syms[a] + ("" if a == v else "+0x%x" % (v-a))
md = Cs(CS_ARCH_ARM64, 0); md.detail = True
o = v2o(ADDR); f.seek(o); code = f.read(LEN)
pages = {}
for ins in md.disasm(code, ADDR):
    ann = ""
    if ins.mnemonic == "adrp":
        try: pages[ins.reg_name(ins.operands[0].reg)] = ins.operands[1].imm
        except Exception: pass
    elif ins.mnemonic == "add" and len(ins.operands) == 3:
        try:
            rn = ins.reg_name(ins.operands[1].reg)
            if rn in pages and ins.operands[2].type == 2:
                tv = pages[rn] + ins.operands[2].imm
                pages[ins.reg_name(ins.operands[0].reg)] = tv
                s = cstr(tv)
                if s: ann = '  ; "%s"' % s
        except Exception: pass
    elif ins.mnemonic in ("bl", "b") and ins.operands and ins.operands[0].type == 1:
        nm = near(ins.operands[0].imm)
        if nm: ann = "  ; -> %s" % nm
    print("0x%x: %-8s %s%s" % (ins.address, ins.mnemonic, ins.op_str, ann))
