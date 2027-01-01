#!/usr/bin/env python3
"""不依赖 section header 的 ELF 符号/重定位解析（Android SHF_COMPRESSED 兼容）。
用法:
  python elfsym.py <so> syms [filter_regex]
  python elfsym.py <so> plt  [filter_regex]     # 列出 JMPREL(PLT) 重定位 -> GOT 地址
  python elfsym.py <so> imports
"""
import sys, struct, re

class Elf:
    def __init__(self, path):
        self.f = open(path, 'rb')
        self.d = self.f.read()
        d = self.d
        assert d[:4] == b'\x7fELF' and d[4] == 2, 'need ELF64'
        self.phoff = struct.unpack_from('<Q', d, 0x20)[0]
        self.phentsize, self.phnum = struct.unpack_from('<HH', d, 0x36)
        self.loads = []
        self.dyn = None
        for i in range(self.phnum):
            o = self.phoff + i * self.phentsize
            p_type, p_flags = struct.unpack_from('<II', d, o)
            p_offset, p_vaddr, p_paddr, p_filesz, p_memsz, p_align = struct.unpack_from('<QQQQQQ', d, o + 8)
            if p_type == 1:
                self.loads.append((p_vaddr, p_offset, p_filesz))
            elif p_type == 2:
                self.dyn = (p_vaddr, p_offset, p_filesz)
        self.D = {}
        if self.dyn:
            va, off, sz = self.dyn
            for k in range(0, sz, 16):
                tag, val = struct.unpack_from('<QQ', d, off + k)
                if tag == 0: break
                self.D.setdefault(tag, []).append(val)
        self.symtab = self.D.get(6, [None])[0]
        self.strtab = self.D.get(5, [None])[0]
        self.syment = self.D.get(11, [24])[0]
        self.jmprel = self.D.get(23, [None])[0]
        self.pltrelsz = self.D.get(2, [0])[0]
        self.pltgot = self.D.get(3, [None])[0]
        self.rela = self.D.get(7, [None])[0]
        self.relasz = self.D.get(8, [0])[0]

    def v2o(self, v):
        for va, off, sz in self.loads:
            if va <= v < va + sz:
                return off + v - va
        return None

    def cstr(self, v, n=400):
        o = self.v2o(v)
        if o is None: return None
        b = self.d[o:o + n]
        z = b.find(b'\0')
        if z < 0: return None
        try: return b[:z].decode('utf-8', 'replace')
        except Exception: return None

    def sym(self, idx):
        o = self.v2o(self.symtab + idx * self.syment)
        if o is None: return None
        st_name, st_info, st_other, st_shndx, st_value, st_size = struct.unpack_from('<IBBHQQ', self.d, o)
        return dict(name=self.cstr(self.strtab + st_name) or '', info=st_info,
                    shndx=st_shndx, value=st_value, size=st_size)

    def nsyms(self):
        # 用 strtab 起点估算符号数（symtab 紧邻 strtab）
        if self.symtab is None or self.strtab is None: return 0
        if self.strtab > self.symtab:
            return (self.strtab - self.symtab) // self.syment
        return 4096

    def symbols(self):
        out = []
        for i in range(self.nsyms()):
            s = self.sym(i)
            if s: out.append(s)
        return out

    def plt_relocs(self):
        """返回 [(got_addr, symname, type)]"""
        out = []
        if self.jmprel is None: return out
        o = self.v2o(self.jmprel)
        for k in range(0, self.pltrelsz, 24):
            r_off, r_info, r_add = struct.unpack_from('<QQq', self.d, o + k)
            si = r_info >> 32
            t = r_info & 0xffffffff
            s = self.sym(si)
            out.append((r_off, s['name'] if s else '?', t))
        return out


def main():
    so, cmd = sys.argv[1], sys.argv[2]
    filt = re.compile(sys.argv[3], re.I) if len(sys.argv) > 3 else None
    e = Elf(so)
    if cmd == 'syms':
        for s in e.symbols():
            if s['value'] and s['shndx'] != 0 and (s['info'] & 0xf) == 2:
                if filt and not filt.search(s['name']): continue
                print('0x%x\t0x%x\t%s' % (s['value'], s['size'], s['name']))
    elif cmd == 'plt':
        for got, nm, t in e.plt_relocs():
            if filt and not filt.search(nm): continue
            print('GOT 0x%x\ttype=%d\t%s' % (got, t, nm))
    elif cmd == 'imports':
        for s in e.symbols():
            if s['shndx'] == 0 and s['name']:
                if filt and not filt.search(s['name']): continue
                print(s['name'])
    elif cmd == 'info':
        print('loads', [(hex(a), hex(b), hex(c)) for a, b, c in e.loads])
        print('nsyms', e.nsyms(), 'pltrelsz', e.pltrelsz, 'pltgot', hex(e.pltgot or 0))

if __name__ == '__main__':
    main()