"""Verify an activated snapshot from Book Sync without changing it or printing any private card content."""
import argparse,sys,gzip,json,sqlite3,tempfile
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from book_sync import Client,PREFIX,digest

def check(client,pack,export):
    raw=client.get(PREFIX+'manifest')
    if not raw or raw!=(pack/'manifest').read_bytes():raise ValueError('Not the selected snapshot')
    if client.get(PREFIX+'known')!=(pack/'known').read_bytes():raise ValueError('Wrong word index')
    manifest=json.loads(raw)
    receipts=client.listing(PREFIX+'data/')
    for h in json.loads((pack/'files.json').read_text()):
        if receipts.get(PREFIX+'data/'+h)!='sha256:'+h:raise ValueError('Stored digest mismatch')
    def download(k):
        b=client.get(PREFIX+'data/'+k)
        if not b or digest(b)!=k:raise ValueError('Download mismatch')
        return b
    with ThreadPoolExecutor(max_workers=4) as pool:
        collection=json.loads(gzip.decompress(b''.join(pool.map(download,manifest['root']))))
        snapshot=gzip.decompress(b''.join(pool.map(download,manifest['archive'])))
        for _ in pool.map(download,collection['offline'][::17]):pass
    if digest(snapshot)!=digest((export/'snapshot.anki2').read_bytes()):raise ValueError('Archive mismatch')
    with tempfile.TemporaryDirectory() as td:
        path=Path(td)/'collection.anki2'
        path.write_bytes(snapshot)
        db=sqlite3.connect(path.as_uri()+'?mode=ro',uri=True)
        db.create_collation('unicase',lambda a,b:(a.lower()>b.lower())-(a.lower()<b.lower()))
        if db.execute('pragma quick_check').fetchone()[0]!='ok':raise ValueError('Corrupt database')
        card_ids={str(row[0]) for row in db.execute('select id from cards')}
        if card_ids!={c['id'] for c in collection['cards']}:raise ValueError('Card mismatch')
        source=json.loads((export/'collection.json').read_bytes())
        for a,b in zip(source['cards'],collection['cards'],strict=True):
            if any(a[k]!=b[k] for k in ['state','due','reps','suspended','position','lapses','id','noteId','deckId','step']):
                raise ValueError('Schedule changed')
        print(len(card_ids),'card IDs and schedules match,',db.execute('select count(*) from revlog').fetchone()[0],'review rows,',
              len(collection['media']),'media names.',sum(1 for c in collection['cards'] if c.get('estimatedMemory')),'estimated histories.')
        db.close()
if __name__=='__main__':
    p=argparse.ArgumentParser()
    p.add_argument('pack',type=Path)
    p.add_argument('export',type=Path)
    p.add_argument('--library',type=Path,required=True)
    p.add_argument('--token',type=Path,default=Path.home()/'.hoshi-token')
    args=p.parse_args()
    client=Client(args.token)
    if client.account!=args.library.read_text().strip():raise RuntimeError('Wrong account')
    check(client,args.pack,args.export)
