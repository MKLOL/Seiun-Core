"""Local desktop host for Seiun Study. The browser never sees the user's Book Sync token."""
import argparse, base64, hmac, json, os, re, secrets, tempfile, threading, webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from datetime import datetime
from book_sync import Client, EVENT, PREFIX, read_token, DATA_LIMIT, MANIFEST_LIMIT

class DesktopSession:
    """Unlock only this token's IndexedDB cache. Recheck Book Sync before syncing."""
    def __init__(self,credential,cache):
        self.credential=credential
        self.lock=threading.Lock()
        self.client=None
        token=read_token(credential)
        def signature(account):
            return hmac.digest(token.encode(),b'Seiun Study account v1\0'+account.encode(),'sha256').hex()
        try:
            account,tag=cache.read_text(encoding='ascii').split()
            if re.fullmatch('[0-9a-f]{64}',account) and secrets.compare_digest(tag,signature(account)):
                self.account=account
                return
        except (OSError,ValueError):
            pass
        self.client=Client(credential)
        if self.client.token!=token:raise ValueError('Credential changed')
        self.account=self.client.account
        try:
            cache.parent.mkdir(parents=True,mode=0o700,exist_ok=True)
            with tempfile.TemporaryDirectory(dir=cache.parent) as temp:
                path=Path(temp)/'account'
                path.write_text(self.account+' '+signature(self.account),encoding='ascii')
                path.chmod(0o600)
                os.replace(path,cache)
        except OSError:
            print('Unable to cache the account for offline startup.')

    def connect(self):
        with self.lock:
            if self.client is None:
                online=Client(self.credential,quick=True)
                if online.account!=self.account:raise ValueError('Book Sync account changed. Reopen Study.')
                self.client=online
            return self.client

# The standalone Python host has no Rust runtime. Its RPCs must pass the same
# fixtures/study/bridge.json contract as the native sync.study-access operation.
def review_limit(op, key, value):
    if not key.startswith(PREFIX): raise ValueError('Invalid key')
    path=key[len(PREFIX):]
    if op=='get':
        sizes={'manifest':MANIFEST_LIMIT,'new-order':512<<10,'duplicates':5}
        if path in sizes: return sizes[path]
        if re.fullmatch(EVENT,key): return 8192
        if re.fullmatch('data/[a-f0-9]{64}',path): return DATA_LIMIT
        if re.fullmatch('notes/[a-f0-9]{64}',path): return 16<<20
    elif op=='list' and path in ('notes/','events/'):
        if value:
            if not re.fullmatch(r'[0-9T:.Z+-]{20,40}',value): raise ValueError('Invalid cursor')
            if not datetime.fromisoformat(value.replace('Z','+00:00')).tzinfo: raise ValueError('Missing zone')
        return 0
    elif op=='put':
        if path=='duplicates' and value in ('true','false'): return 5
        if (re.fullmatch(r'events/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}',path)
            and len(value.encode())<=8192 and valid_event(path[7:],json.loads(value))):
            return 8192
    raise ValueError('Invalid Study request')

def valid_event(event_id,e):
    if not isinstance(e,dict) or type(e.get('v')) is not int or e['v']!=1 or e.get('id')!=event_id:return False
    if type(e.get('time')) is not int or abs(e['time'])>=2**53:return False
    kind=e.get('type')
    if kind=='undo':return isinstance(e.get('target'),str) and bool(e['target'])
    if kind=='settings':return isinstance(e.get('changes'),dict)
    if not isinstance(e.get('card'),str) or not e['card']:return False
    if kind=='rate':return type(e.get('rating')) is int and e['rating'] in range(1,5)
    if kind=='suspend':return isinstance(e.get('value'),bool)
    return kind=='bury' and isinstance(e.get('value',True),bool)

def rpc(session,request):
    key=request.get('key','')
    op=request['op']
    if op=='identity':return session.account
    # A still-open tab can inherit the new HTTP cookie when another profile starts.
    if request.get('account')!=session.account:raise ValueError('Wrong account')
    value=request.get('value','')
    limit=review_limit(op,key,value)
    client=session.connect()
    if op=='get':
        raw=client.get(key)
        if raw is not None and len(raw)>limit: raise ValueError('Study response too large')
        return None if raw is None else base64.b64encode(raw).decode()
    if op=='list':
        return list(client.records(key,value).values())
    if op=='put':
        client.put(key,value.encode())
        return True
    raise ValueError()

class Page(BaseHTTPRequestHandler):
    def log_message(self,*args):pass
    def answer(self,status=200,body=b'',mime='application/json',login=False):
        self.send_response(status)
        if login:
            self.send_header('Set-Cookie','study='+self.server.secret+'; HttpOnly; SameSite=Strict; Path=/')
            self.send_header('Location','/')
        self.send_header('Content-Type',mime)
        self.send_header('Cache-Control','no-store')
        self.send_header('Referrer-Policy','no-referrer')
        self.send_header('X-Frame-Options','DENY')
        self.send_header('X-Content-Type-Options','nosniff')
        self.send_header('Content-Length',str(len(body)))
        self.end_headers()
        try:self.wfile.write(body)
        except (BrokenPipeError,ConnectionResetError):pass  # Leaving a card can cancel media requests.
    def valid(self):
        return self.headers.get('Host')==self.server.host and 'study='+self.server.secret in self.headers.get('Cookie','').split('; ')
    def do_GET(self):
        if self.headers.get('Host')==self.server.host and self.path=='/open/'+self.server.start:
            self.server.start=secrets.token_hex(32)
            return self.answer(303,login=True)
        if not self.valid() or self.path!='/':return self.answer(403)
        self.answer(200,self.server.html,'text/html; charset=utf-8')
    def do_POST(self):
        if (not self.valid() or self.path!='/rpc' or self.headers.get('Origin')!='http://'+self.server.host
            or self.headers.get('Content-Type')!='application/json'):return self.answer(403)
        try:
            size=int(self.headers['Content-Length'])
            if not 0<size<=16384:raise ValueError()
            value=rpc(self.server.client,json.loads(self.rfile.read(size)))
        except Exception:return self.answer(503)
        self.answer(200,json.dumps(value).encode())

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('--token',type=Path,default=Path.home()/'.hoshi-token')
    args=parser.parse_args()
    with ThreadingHTTPServer(('127.0.0.1',49762),Page) as server:
        server.host='127.0.0.1:49762'
        server.html=(Path(__file__).parent/'dist/study.html').read_bytes()
        cache=Path.home()/'Library'/'Application Support'/'Seiun Study'/'account-v1'
        server.client=DesktopSession(args.token,cache)
        server.start=secrets.token_hex(32)
        server.secret=secrets.token_hex(32)
        print('Seiun Study is running on this Mac. Close this window to stop it.')
        threading.Timer(.3,webbrowser.open,args=('http://'+server.host+'/open/'+server.start,)).start()
        try:server.serve_forever()
        except KeyboardInterrupt:pass
if __name__=='__main__':main()
