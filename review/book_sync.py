"""Book Sync v1 transport. No redirects, raw authorizations or card bodies in logs."""
import hashlib, json, re, time, urllib.error, urllib.parse, urllib.request
from pathlib import Path

MANIFEST_LIMIT=256<<10
DATA_LIMIT=1<<20
API='https://seiun.moe/api/book_sync/v1/'
PREFIX='study/v1/'
READ=r'study/v1/(manifest|known|duplicates|new-order|data/[a-f0-9]{64}|notes/[a-f0-9]{64}|events/[a-f0-9-]{36})'
EVENT=r'study/v1/events/[a-f0-9-]{36}'

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args):return None

def digest(data):
    return hashlib.sha256(data).hexdigest()

def read_token(credential):
    token=credential.read_text().strip()
    if not token or not token.isascii() or not token.isprintable():raise ValueError('Invalid token')
    return token

class Client:
    def __init__(self,credential,*,quick=False):
        self.token=read_token(credential)
        check={'attempts':1,'timeout':8} if quick else {}
        ident=json.loads(self.fetch('reader-bookmarks?after='+'f'*64,**check))['library']
        if not re.fullmatch(r'[a-f0-9]{64}',ident):raise ValueError('Invalid account')
        self.account=ident

    def fetch(self,path,data=None,*,attempts=5,timeout=40):
        req=urllib.request.Request(API+path,data,headers={'Authorization':'Bearer '+self.token,
            'Content-Type':'application/octet-stream' if path.startswith('kv/'+PREFIX+'data/') else 'application/json',
            'Accept-Encoding':'identity'},method='GET' if data is None else 'PUT')
        if data is not None and re.fullmatch('kv/'+EVENT,path):
            req.add_header('If-None-Match','*')
        for attempt in range(attempts):
            try:
                with urllib.request.build_opener(NoRedirect()).open(req,timeout=timeout) as r:
                    content=r.read(16*1024*1024+1)
                    if len(content)>16*1024*1024:raise ValueError('Response too large')
                    return content
            except urllib.error.HTTPError as e:
                if e.code==404 and data is None:return None
                if e.code not in (429,500,502,503,504) or attempt==attempts-1:raise
            except OSError:
                if attempt==attempts-1:raise
            time.sleep(2**attempt)

    def get(self,key):
        if not re.fullmatch(READ,key):raise ValueError('Invalid key')
        return self.fetch('kv/'+key)

    def put(self,key,value):
        if key==PREFIX+"new-order":raise ValueError("Read only")
        if not re.fullmatch(READ,key):raise ValueError('Invalid key')
        try:
            receipt=json.loads(self.fetch('kv/'+key,value))
        except urllib.error.HTTPError as error:
            if error.code in (409,412) and re.fullmatch(EVENT,key) and self.get(key)==value:return
            raise
        if receipt.get('etag')!='sha256:'+digest(value) or receipt.get('size')!=len(value) or receipt.get('key')!=key:
            raise ValueError('Unverified upload')

    def records(self,prefix,since=''):
        if since and not re.fullmatch(r'[0-9T:.Z+-]{20,35}',since):raise ValueError('Invalid cursor')
        if prefix not in [PREFIX+k for k in ('events/','notes/','data/')]:raise ValueError('Invalid prefix')
        entries={}
        cursor=''
        while True:
            page=json.loads(self.fetch('kv?'+urllib.parse.urlencode(dict(prefix=prefix,cursor=cursor,limit=1000,since=since))))
            for row in page['keys']:
                if not row['key'].startswith(prefix):raise ValueError('Misrouted response')
                entries[row['key']]=row
            if not page['truncated']:return entries
            if not page['nextCursor'] or page['nextCursor']<=cursor:raise ValueError('Invalid cursor')
            cursor=page['nextCursor']

    def listing(self,prefix):
        return {k:v['etag'] for k,v in self.records(prefix).items()}

def load_snapshot(manifest,read):
    import gzip
    header=json.loads(manifest)
    if header['v']!=1 or header['fsrs']!=7:raise ValueError('Unsupported snapshot')
    parts=[]
    for name in header['root']:
        if not re.fullmatch('[a-f0-9]{64}',name):raise ValueError('Invalid root')
        data=read(name)
        if not data or digest(data)!=name:raise ValueError('Snapshot changed')
        parts.append(data)
    doc=json.loads(gzip.decompress(b''.join(parts)))
    if len(doc['cards'])!=header['cards'] or len(doc['media'])!=header['media']:raise ValueError('Invalid snapshot')
    return doc

# Older imports did not record these queue/display options. Accept them once,
# while keeping every previously published deck setting (including weights) pinned.
ADDITIVE_OPTIONS = {
    'newMix', 'interdayLearningMix', 'newCardsIgnoreReviewLimit', 'newPerDayMinimum',
    'learnAheadSecs', 'reviewOrder', 'newSortOrder', 'newGatherPriority', 'skipQuestionOnReplay',
}

def active_queue(card):
    if card['state'] not in (1,3):return card['state']
    if card.get('ankiQueue') in (1,3):return card['ankiQueue']
    # A negative queue hides whether the learning step was due in seconds or days.
    if 'ankiDue' not in card:raise ValueError('Cannot recover the original learning queue')
    return 1 if card['ankiDue']>10000000 else 3

def check_additions(previous,latest):
    from datetime import date, datetime, time
    decks={d['id']:d for d in latest['decks']}
    if len(decks)!=len(latest['decks']) or latest['defaultDeck']!=previous['defaultDeck']:
        raise ValueError('Deck identity changed')
    for old in previous['decks']:
        current=decks.get(old['id'])
        if current is None:raise ValueError('Deck removed')
        additions={k:v for k,v in current['options'].items() if k in ADDITIVE_OPTIONS and k not in old['options']}
        expected={**old,'options':{**old['options'],**additions}}
        if date.fromisoformat(current['studyDay'])>date.fromisoformat(old['studyDay']):
            # Counters and temporary overrides expire even if no cards have been touched.
            expected.update(studyDay=current['studyDay'],newToday=0,reviewToday=0)
            expected.pop('newLimitToday',None)
            expected.pop('reviewLimitToday',None)
        if current!=expected:
            raise ValueError('Deck settings or counts changed. Repack with the original --baseline.')
    index={c['id']:c for c in latest['cards']}
    if len(latest['cards'])!=len(index) or len(previous['cards'])>=len(index):raise ValueError('No additional cards')
    # Every user's edit, rating, suspension and ID must survive an incremental transfer.
    for card in previous['cards']:
        current=index.get(card['id'])
        deck=decks[card['deckId']]
        expected=card
        if (card.get('ankiQueue') in (-2,-3) and card.get('buried')
                and date.fromisoformat(card['buried'])<date.fromisoformat(deck['studyDay'])):
            expected=dict(expected,buried=None,ankiQueue=active_queue(card))
        # Older snapshots stored only the local rollover timestamp. Backfill its
        # calendar day once, without allowing either date or timestamp to move.
        if current and 'dueDay' in current and 'dueDay' not in card and active_queue(card) in (2,3):
            day=datetime.fromtimestamp(card['due']/1000).date()
            cutoff=datetime.combine(day,time(deck['options']['rollover']))
            if int(cutoff.timestamp()*1000)==card['due']:
                expected=dict(expected,dueDay=day.isoformat())
        if current!=expected:raise ValueError('Existing cards changed. Reconcile before extending.')
    for field in ('media','css'):
        if any(latest[field].get(k)!=value for k,value in previous[field].items()):
            raise ValueError('Existing media or styles changed. Repack with the original --baseline.')
    if not set(previous['offline']).issubset(latest['offline']):raise ValueError('Offline media would be removed')

def restore_baseline(client,root):
    """Rebuild only the inputs to --baseline on a new Mac, without changing the library."""
    from functools import lru_cache
    manifest=client.get(PREFIX+'manifest')
    if not manifest:raise ValueError('No existing import')
    root.mkdir(mode=0o700)
    data=root/'data'
    data.mkdir(mode=0o700)
    @lru_cache(maxsize=8)
    def chunk(name):
        if not re.fullmatch('[a-f0-9]{64}',name):raise ValueError('Invalid chunk')
        file=data/name
        raw=file.read_bytes() if file.exists() else client.get(PREFIX+'data/'+name)
        if not raw or digest(raw)!=name:raise ValueError('Invalid baseline chunk')
        if not file.exists():file.write_bytes(raw)
        return raw
    doc=load_snapshot(manifest,chunk)
    index={}
    for _,parts in doc['media'].values():
        h=hashlib.sha256()
        for name,start,size in parts:
            raw=chunk(name)
            if min(start,size)<0 or start+size>len(raw):raise ValueError('Invalid media offset')
            h.update(raw[start:start+size])
        index[h.hexdigest()]=parts
    if client.get(PREFIX+'manifest')!=manifest:raise ValueError('Library changed during download')
    (root/'optimized-index.json').write_text(json.dumps(index))
    (root/'manifest').write_bytes(manifest)

def extension(client,new,root):
    """Allow a later snapshot only as an additive import, never a reset."""
    raw=client.get(PREFIX+'manifest')
    if raw is None or raw==new:return raw
    previous=load_snapshot(raw,lambda key:client.get(PREFIX+'data/'+key))
    latest=load_snapshot(new,lambda key:(root/'data'/key).read_bytes())
    check_additions(previous,latest)
    return raw

def publish(client,root,stage,extend=False):
    from concurrent.futures import ThreadPoolExecutor
    data=root/'data'
    names=json.loads((root/'files.json').read_text())
    manifest=(root/'manifest').read_bytes()
    known=(root/'known').read_bytes()
    # Reject imports that a supported reader could not open, before any PUT.
    if len(manifest)>MANIFEST_LIMIT or len(known)>16<<20:raise ValueError('Oversized Study index')
    for name in names:
        if not re.fullmatch('[0-9a-f]{64}',name):raise ValueError('Invalid chunk')
        if (data/name).stat().st_size>DATA_LIMIT:raise ValueError('Oversized Study chunk')
    baseline=extension(client,manifest,root) if extend else None
    old_known=client.get(PREFIX+'known') if extend else None
    if old_known and not set(json.loads(old_known)).issubset(json.loads(known)):raise ValueError('Would remove known words')
    def preflight():
        existing=client.get(PREFIX+'manifest')
        if existing not in (baseline,manifest):raise RuntimeError('A different import is already active. No replacement permitted.')
        previous=client.get(PREFIX+'known')
        if previous not in (old_known,known):raise RuntimeError('Another word list is present')
    preflight()
    uploaded=client.listing(PREFIX+'data/')
    def transfer(name):
        key=PREFIX+'data/'+name
        if key in uploaded:
            if uploaded[key]!='sha256:'+name:raise ValueError('Existing chunk differs')
            return
        raw=(data/name).read_bytes()
        if digest(raw)!=name:raise ValueError('Changed chunk')
        client.put(key,raw)
    with ThreadPoolExecutor(max_workers=5) as pool:
        for i,_ in enumerate(pool.map(transfer,names),1):
            if i%100==0:print(i,'of',len(names),flush=True)
    uploaded=client.listing(PREFIX+'data/')
    if any(uploaded.get(PREFIX+'data/'+k)!='sha256:'+k for k in names):raise RuntimeError('Incomplete upload')
    print('Verified',len(names),'stored receipts.')
    if stage:return
    preflight()
    for key,raw in [('known',known),('manifest',manifest)]:
        if client.get(PREFIX+key)!=raw:client.put(PREFIX+key,raw)
        if client.get(PREFIX+key)!=raw:raise RuntimeError('Readback failed')
    print('Published and verified',json.loads(manifest)['cards'],'cards')

if __name__=='__main__':
    import argparse
    ap=argparse.ArgumentParser()
    ap.add_argument('pack',type=Path)
    ap.add_argument('--library',type=Path,required=True)
    ap.add_argument('--token',type=Path,default=Path.home()/'.hoshi-token')
    ap.add_argument('--publish',action='store_true')
    ap.add_argument('--extend',action='store_true')
    ap.add_argument('--restore-baseline',action='store_true',help='Read only. Recover the previous pack for --baseline into a new folder.')
    args=ap.parse_args()
    if args.restore_baseline and (args.publish or args.extend):ap.error('Restore must be run separately')
    client=Client(args.token)
    if client.account!=args.library.read_text().strip():raise RuntimeError('Wrong account')
    if args.restore_baseline:restore_baseline(client,args.pack)
    else:publish(client,args.pack,not args.publish,extend=args.extend)
