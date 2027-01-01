import re,sys,os
files=[os.path.join(sys.argv[1],"libvivosat.so"),os.path.join(sys.argv[1],"camera.qcom.so")]
pat=re.compile(r"(third ?app|thirdparty|third_party|3rd|foldstate|foldable|coverdetect|black ?frame|unusable|satparam|selfie_capture|system_camera|privapp|com\.android\.camera|callingPackage|packages?Name|zoom.*(min|limit|block|disable)|0\.6)",re.I)
for f in files:
    data=open(f,"rb").read()
    strs=re.findall(rb"[\x20-\x7e]{5,}",data)
    seen=set(); hits=[]
    for s in strs:
        t=s.decode("ascii","ignore")
        if pat.search(t) and t not in seen:
            seen.add(t); hits.append(t)
    print("\n===== %s : %d ====="%(os.path.basename(f),len(hits)))
    for t in hits[:200]: print(t[:220])
