import re,glob,os,sys
kw=re.compile(r"(third|3rd|cover|fold|sat|zoom|ultra|wide|black|package|privapp|system_camera|camera3rd|identity|uid)",re.I)
for f in glob.glob(os.path.join(sys.argv[1],"*.so"))+glob.glob(os.path.join(sys.argv[1],"camera3rd-provider")):
    data=open(f,"rb").read()
    strs=re.findall(rb"[\x20-\x7e]{5,}",data)
    hits=[]
    seen=set()
    for s in strs:
        t=s.decode("ascii","ignore")
        if kw.search(t) and t not in seen:
            seen.add(t); hits.append(t)
    print("\n===== %s (%d hits) ====="%(os.path.basename(f),len(hits)))
    for t in hits[:120]: print(t[:200])
