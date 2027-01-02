"""Immutable Book Sync chunks, with a tiny last-written manifest. Input and output are private."""
import argparse, gzip, hashlib, json, os, re, shutil, subprocess, sys, unicodedata
from collections import Counter
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from book_sync import check_additions, load_snapshot

def encode(o):
    return json.dumps(o, ensure_ascii=False, separators=(',',':'), allow_nan=False).encode()
def digest(b):
    return hashlib.sha256(b).hexdigest()

class Chunks:
    def __init__(self, root, limit=768*1024):
        self.root=root
        self.root.mkdir(mode=0o700,parents=True,exist_ok=True)
        self.limit=limit
        self.chunk=bytearray()
        self.parts=[]
        self.names=set()
    def flush(self):
        if not self.chunk:return
        name=digest(self.chunk)
        if not (self.root/name).exists(): (self.root/name).write_bytes(self.chunk)
        for p in self.parts: p[0]=name
        self.chunk.clear()
        self.parts.clear()
        self.names.add(name)
    def add(self,data):
        items=[]
        if len(self.chunk)+len(data)>self.limit:self.flush()
        for start in range(0,len(data),self.limit):
            buf=data[start:start+self.limit]
            part=[None,len(self.chunk),len(buf)]
            self.parts.append(part)
            items.append(part)
            self.chunk.extend(buf)
            if len(self.chunk)==self.limit:self.flush()
        return items
    def separate(self,data):
        self.flush()
        parts=self.add(data)
        self.flush()
        return [p[0] for p in parts]

def migrate(doc):
    options={d['id']:d['options'] for d in doc['decks']}
    raw=b'\n'.join(encode({'card':c,'history':c['history'],'options':options[c['deckId']]}) for c in doc['cards'])
    result=subprocess.run(['node',str(Path(__file__).with_name('schedule.mjs')),'--calibrate'],
                          input=raw,stdout=subprocess.PIPE,check=True)
    cards=[json.loads(line) for line in result.stdout.splitlines()]
    for a,b in zip(doc['cards'],cards,strict=True):
        if any(a[k]!=b[k] for k in ['id','noteId','deckId','due','state','suspended','reps','lapses','position']):
            raise ValueError('Import would change a scheduled card')
        if a['state'] and not b.get('memory'):raise ValueError('No FSRS state')
    doc['cards']=cards

def pack(root,export,media,out,baseline=None):
    os.umask(0o077)
    info=json.loads((export/'report.json').read_text())
    if info['missing'] or info['emptyKeys']:raise ValueError('Incomplete source')
    for file,sha in info['sha256'].items():
        if digest((export/file).read_bytes())!=sha:raise ValueError('Export changed')
    doc=json.loads((export/'collection.json').read_text())
    metadata=json.loads((export/'media.json').read_text())
    references=set(json.loads((export/'references.json').read_text()))
    entries=json.loads((root/'optimized.json').read_text())
    if set(entries)!=set(metadata):raise ValueError('Rerun media optimization for updated collection')
    prior=None
    previous={}
    if baseline is not None or (out/'manifest').exists():
        baseline=baseline or out
        prior=load_snapshot((baseline/'manifest').read_bytes(),lambda h:(baseline/'data'/h).read_bytes())
        previous=json.loads((baseline/'optimized-index.json').read_text())
    # Existing review events must keep their original FSRS model, including the
    # default model. Apply a fresh fit only to decks that have no prior snapshot.
    weights=json.loads((root/'weights.json').read_text()) if (root/'weights.json').is_file() else {}
    if prior:
        for deck in prior['decks']:
            weights[deck['id']]=deck['options'].get('weights')
    for deck in doc['decks']:
        if weights.get(deck['id']):deck['options']['weights']=weights[deck['id']]
    migrate(doc)
    writer=Chunks(out/'data')
    # Reuse packs when Anki syncs during migration. One new file must not repack its neighbors.
    doc['media']={}
    used=set()
    saved={}
    totals=Counter()
    files=sorted(entries, key=lambda k:(k not in references,entries[k]['mime'].split('/')[0],k))
    for name in files:
        entry=entries[name]
        orig=metadata[name]['sha256']
        if orig!=entry['original'] or Path(name).name!=name:raise ValueError('Media changed')
        file=(root/'converted'/orig) if entry['converted'] else media/name
        data=file.read_bytes()
        if digest(data)!=entry['sha256']:raise ValueError('File changed')
        sha=entry['sha256']
        if sha not in saved:
            parts=previous.get(sha)
            if parts:
                for chunk,_,_ in parts:
                    if not re.fullmatch('[a-f0-9]{64}',chunk):raise ValueError('Invalid chunk')
                    target=writer.root/chunk
                    if not target.exists():
                        source=baseline/'data'/chunk
                        if digest(source.read_bytes())!=chunk:raise ValueError('Invalid baseline chunk')
                        try:os.link(source,target)
                        except OSError:shutil.copyfile(source,target)
                    writer.names.add(chunk)
                saved[sha]=parts
            else:saved[sha]=writer.add(data)
        parts=saved[sha]
        if name in references:
            used.add(name)
            totals['referencedBytes']+=len(data)
        doc['media'][name]=[entry['mime'],parts]
        totals['mediaBytes']+=len(data)
    writer.flush()
    if used!=references:raise ValueError('Unresolved references')
    # Retain the complete database, including deleted-card history, note templates and presets.
    archive=writer.separate(gzip.compress((export/'snapshot.anki2').read_bytes(),compresslevel=5,mtime=0))
    doc['offline']=sorted({p[0] for n in used for p in doc['media'][n][1]})
    doc['css']={}
    mined=Counter()
    known=set()
    for c in doc['cards']:
        style=c.pop('css')
        doc['css'][c['modelId']]=style
        if 'Expression' in c['fields']:mined[c['deckId']]+=1
        known.add(digest(unicodedata.normalize('NFC',c['word'].strip()).encode()))
        # Original fields, templates and every rating remain in the DB and static HTML.
        c['kind']='kanji' if 'kanji' in c['fields'] else 'word'
        c.pop('fields')
        c.pop('history')
    doc['defaultDeck']=prior['defaultDeck'] if prior else (mined.most_common(1)[0][0] if mined else doc['decks'][0]['id'])
    if prior and prior!=doc:check_additions(prior,doc)
    cards=writer.separate(gzip.compress(encode(doc),compresslevel=5,mtime=0))
    manifest={'v':1,'root':cards,'archive':archive,'sha256':info['sha256']['snapshot.anki2'],
              'cards':len(doc['cards']),'media':len(entries),'fsrs':7}
    print(dict(totals),len(entries),'files',len(writer.names),'chunks',
          sum((writer.root/k).stat().st_size for k in writer.names),'bytes, initial',
          sum((writer.root/k).stat().st_size for k in cards),'bytes, referenced chunks',
          sum((writer.root/k).stat().st_size for k in doc['offline']))
    # Round-trip all file offsets and the snapshot. No reads from the user's profile.
    from functools import lru_cache
    @lru_cache(maxsize=6)
    def read(key):
        b=(writer.root/key).read_bytes()
        if digest(b)!=key:raise ValueError('Bad chunk')
        return b
    for k in writer.names:read(k)
    for name,(_,parts) in doc['media'].items():
        if digest(b''.join(read(k)[i:i+n] for k,i,n in parts))!=entries[name]['sha256']:raise ValueError('Media mismatch')
    if digest(gzip.decompress(b''.join(map(read,archive))))!=manifest['sha256']:raise ValueError('Archive mismatch')
    (out/'optimized-index.json').write_bytes(encode(saved))
    (out/'known').write_bytes(encode(sorted(known)))
    (out/'files.json').write_bytes(encode(sorted(writer.names)))
    (out/'manifest').write_bytes(encode(manifest))
    print('Round-trip verified.')
if __name__=='__main__':
    p=argparse.ArgumentParser()
    for k in ('root','export','media','out'):p.add_argument(k,type=Path)
    p.add_argument('--baseline',type=Path,help='Previously published pack, when writing to a new output directory')
    args=p.parse_args()
    pack(**vars(args))
