"""Make smaller derivative files only. Keep original names as lookup keys, MIME separately."""
import argparse, hashlib, io, json, mimetypes, os, subprocess, tempfile
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
from collections import Counter
from PIL import Image

def audio(src):
    # Voice clips, no normalization or trimming. Decode both copies for duration validation.
    with tempfile.TemporaryDirectory() as td:
        out = Path(td)/"clip.m4a"
        subprocess.run(["ffmpeg","-v","error","-nostdin","-xerror","-i",str(src),"-map","0:a:0","-vn",
                        "-map_metadata","-1","-c:a","aac","-ac","1","-ar","32000","-b:a","56k","-movflags","+faststart",str(out)],
                       check=True,stderr=subprocess.DEVNULL,timeout=60)
        if out.stat().st_size >= src.stat().st_size * .87: return None
        def duration(path):
            return float(subprocess.check_output(["ffprobe","-v","error","-select_streams","a:0","-show_entries",
                        "stream=duration","-of","csv=p=0",str(path)],stderr=subprocess.DEVNULL,timeout=15))
        if abs(duration(src) - duration(out)) > .12: return None
        return out.read_bytes()

def image(data):
    with Image.open(io.BytesIO(data)) as im:
        if getattr(im,"is_animated",False) or im.getexif().get(274,1)!=1 or im.width*im.height>20_000_000: return None
        original = im.convert("RGBA")
        buf = io.BytesIO()
        original.save(buf,format="WEBP",quality=89,method=4,exact=True)
        raw = buf.getvalue()
        if len(raw) >= len(data)*.92: return None
        with Image.open(io.BytesIO(raw)) as check:
            check.load()
            if check.size != original.size or check.convert("RGBA").getchannel("A").tobytes()!=original.getchannel("A").tobytes(): return None
        return raw

def convert(src, target):
    data = src.read_bytes()
    digest=hashlib.sha256(data).hexdigest()
    ext=src.suffix.lower()
    mime=mimetypes.guess_type(src.name)[0] or "application/octet-stream"
    output=target/digest
    candidate=None
    err=False
    if ext in {".png",".jpg",".jpeg"} and len(data)>1500:
        transform=lambda:image(data)
        newtype="image/webp"
    elif (ext==".mp3" and len(data)>12000) or ext==".wav":
        transform=lambda:audio(src)
        newtype="audio/mp4"
    else: transform=None
    if transform:
        if output.exists(): candidate=output.read_bytes()
        elif not (target/(digest+".keep")).exists():
            try:
                candidate=transform()
                if candidate:
                    with tempfile.NamedTemporaryFile(dir=target,delete=False) as f:
                        f.write(candidate)
                    os.replace(f.name,output)
                else: (target/(digest+".keep")).touch()
            except (OSError,ValueError,subprocess.SubprocessError,Image.DecompressionBombError):
                err=True
    final=candidate or data
    return src.name,dict(original=digest,size=len(data),mime=newtype if candidate else mime,converted=bool(candidate),
                         keptAfterError=err,bytes=len(final),sha256=hashlib.sha256(final).hexdigest())

def main():
    ap=argparse.ArgumentParser()
    ap.add_argument("source",type=Path)
    ap.add_argument("out",type=Path)
    args=ap.parse_args()
    if args.out.resolve().is_relative_to(args.source.resolve()): raise ValueError("Choose a separate directory")
    os.umask(0o077)
    target=args.out/"converted"
    target.mkdir(parents=True,exist_ok=True)
    files=[p for p in sorted(args.source.iterdir()) if not p.is_symlink() and p.is_file()]
    totals=Counter()
    results={}
    with ThreadPoolExecutor(max_workers=7) as pool:
        for index,(name,meta) in enumerate(pool.map(lambda p:convert(p,target),files),1):
            kind=meta["mime"].split("/")[0]
            results[name]=meta
            totals[kind+"_before"]+=meta["size"]
            totals[kind+"_after"]+=meta["bytes"]
            totals["converted"]+=int(meta["converted"])
            totals["keepAfterError"]+=int(meta["keptAfterError"])
            if index%2000==0:print(index,dict(totals),flush=True)
    (args.out/"optimized.json").write_text(json.dumps(results,ensure_ascii=False))
    print(len(results),dict(totals))
if __name__=="__main__":main()
