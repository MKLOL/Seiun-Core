import {test} from 'node:test'
import assert from 'node:assert/strict'
import {webcrypto} from 'node:crypto'
import 'fake-indexeddb/auto'
import {blank,reconstruct,event,queue,noteCard,nextReview} from '../src/engine.js'
import {connect} from '../src/store.js'
import {createHash,randomUUID} from 'node:crypto'
import {gzipSync} from 'node:zlib'
const hash=b=>createHash('sha256').update(b).digest('hex')
const epoch=Date.parse('2026-05-04T18:00:00Z')
const fixture=()=>{
 const doc=blank()
 doc.cards=[{id:'a',word:'音',reading:'おと',deckId:'mined',state:0,due:0,position:1},
            {id:'b',word:'日',deckId:'mined',state:0,due:0,position:2},
            {id:'c',word:'手',deckId:'mined',state:0,due:0,position:0,suspended:true}]
 return doc
}
test('replaying 2 devices and undo preserves one review and its absolute due date',()=>{
 const doc=fixture()
 const a=event('rate',{card:'a',rating:3,due:epoch+671000,interval:0.007},epoch)
 const b=event('rate',{card:'a',rating:4},epoch+2)
 const model=reconstruct(doc,[],[b,a],epoch+2)
 assert.equal(model.cards.get('a').reps,1)
 assert.equal(model.cards.get('a').due,a.due)
 assert.deepEqual(model.conflicts,[b])
 const reset=reconstruct(doc,[],[a,event('undo',{target:a.id},epoch+1)],epoch+2)
 assert.equal(reset.cards.get('a').state,0)
 assert.equal(reset.decks[0].newUsed,0)
})
test('filtered limits, suspension, bury and new cards',()=>{
 const doc=fixture()
 doc.decks[0].options.newLimit=1
 const e=event('bury',{card:'a'},epoch)
 const model=reconstruct(doc,[],[e],epoch)
 assert.deepEqual(queue(model,model.decks[0],epoch).next.map(c=>c.id),['b'])
 assert.equal(queue(model,model.decks[0],epoch+86400000).next[0].id,'a')
 const next=reconstruct(doc,[],[event('rate',{card:'a',rating:3},epoch)],epoch)
 assert.equal(queue(next,next.decks[0],epoch).fresh,0)
 assert.equal(queue(next,next.decks[0],epoch).learning,1)
})
test('native note keeps all media, user deck and word separate from media markup',()=>{
 const m={name:'voice.m4a',mime:'audio/mp4',data:'AAAA'}
 const note={id:'c'.repeat(64),created:epoch,word:'近い',v:1,fields:{ExpressionFurigana:'近[ちか]い',Sentence:'近いよ。'},media:[m]}
 const c=noteCard(note,blank())
 assert.equal(c.reading,'近[ちか]い')
 assert.equal(c.word,'近い')
 assert.equal(c.sentence,'近いよ。')
 assert.equal(c.media[0].name,m.name)
 assert.ok(nextReview(c,blank().decks[0],epoch).length===4)
})
function server(){
 const files=new Map()
 function publish(doc){
   const bytes=gzipSync(JSON.stringify(doc))
   files.set('study/v1/data/'+hash(bytes),bytes)
   files.set('study/v1/manifest',Buffer.from(JSON.stringify({v:1,fsrs:7,cards:doc.cards.length,media:Object.keys(doc.media).length,root:[hash(bytes)]})))
 }
 publish(fixture())
 let offline=false
 function rpc(account){
   return async(op,key,value)=>{
     if(op==='identity')return account
     if(offline)throw Error('offline')
     if(op==='get')return files.get(key)?.toString('base64')??null
     if(op==='put'){files.set(key,Buffer.from(value));return true}
     if(op==='list')return [...files].filter(([k])=>k.startsWith(key)).map(([k,v])=>({key:k,etag:'sha256:'+hash(v)}))
   }
 }
 return {files,rpc,publish,disconnect:()=>offline=true,reconnect:()=>offline=false}
}
function delayRead(rpc,name){
 const started=Promise.withResolvers(),resume=Promise.withResolvers()
 const transport=async(...args)=>{
   const value=await rpc(...args)
   if(args[0]==='get'&&args[1]==='study/v1/'+name){
     started.resolve()
     await resume.promise
   }
   return value
 }
 return {transport,started:started.promise,resume:resume.resolve}
}
test('outbox survives offline exit and another device picks up exactly one review and settings',async()=>{
 const s=server(),user=randomUUID()
 let a=await connect(s.rpc(user))
 await a.sync()
 await a.record(event('rate',{rating:4,card:'a'},epoch))
 await a.record(event('settings',{changes:{furigana:false,example:true}},epoch+5))
 s.disconnect()
 await assert.rejects(a.flush())
 a.close()
 const other=await connect(s.rpc(randomUUID()))
 assert.equal((await other.snapshot()).pending,0)
 a=await connect(s.rpc(user))
 assert.equal((await a.snapshot()).pending,2)
 s.reconnect()
 await a.sync();await a.sync()
 const b=await connect(s.rpc(randomUUID()))
 const x=await b.sync()
 assert.equal(x.events.length,2)
 const result=reconstruct(x.doc,x.notes,x.events)
 assert.equal(result.prefs.example,true)
 assert.equal(result.prefs.furigana,false)
 assert.equal(result.cards.get('a').reps,1)
 assert.equal((await a.snapshot()).pending,0)
})
test('bad checksum cannot replace cached collection',async()=>{
 const s=server(),api=await connect(s.rpc(randomUUID()))
 await api.sync()
 const hash2='0'.repeat(64)
 s.files.set('study/v1/data/'+hash2,Buffer.from('damaged'))
 s.files.set('study/v1/manifest',Buffer.from(JSON.stringify({v:1,fsrs:7,root:[hash2]})))
 await assert.rejects(api.sync(),/verification failed/)
 assert.equal((await api.snapshot()).doc.cards.length,3)
})

test('an open tab adopts a collection another tab installed for the same account',async()=>{
 const s=server(),rpc=s.rpc(randomUUID())
 const a=await connect(rpc)
 await a.sync()
 const b=await connect(rpc),updated=fixture()
 updated.cards.push({...updated.cards[0],id:'new'})
 s.publish(updated)
 await b.sync()
 assert.deepEqual((await a.sync()).doc,updated)
 updated.cards.push({...updated.cards[0],id:'newer'})
 s.publish(updated)
 await b.sync()
 s.disconnect()
 assert.deepEqual((await a.snapshot()).doc,updated)
})

test('a delayed manifest cannot replace a newer collection installed by another tab',async()=>{
 const s=server(),rpc=s.rpc(randomUUID()),delay=delayRead(rpc,'manifest')
 const a=await connect(delay.transport),b=await connect(rpc)
 const pending=a.sync()
 await delay.started
 const updated=fixture()
 updated.cards.push({...updated.cards[0],id:'new'})
 s.publish(updated)
 await b.sync()
 delay.resume()
 assert.deepEqual((await pending).doc,updated)
 const reopened=await connect(rpc)
 assert.deepEqual((await reopened.snapshot()).doc,updated)
})

test('a failed pull waits for the remaining reads and writes before returning',async()=>{
 const s=server(),rpc=s.rpc(randomUUID()),failed=Promise.withResolvers()
 s.files.set('study/v1/duplicates',Buffer.from('true'))
 const delay=delayRead(rpc,'duplicates')
 const api=await connect(async(...args)=>{
    if(args[0]==='list'&&args[1]==='study/v1/notes/'){
       failed.resolve()
       throw Error('offline')
    }
    return delay.transport(...args)
 })
 let returned=false
 const pending=assert.rejects(api.sync(),/offline/).then(()=>{returned=true})
 await Promise.all([failed.promise,delay.started])
 await new Promise(setImmediate)
 const early=returned
 delay.resume()
 await pending
 assert.equal(early,false)
 assert.equal((await api.snapshot()).duplicates,true)
})

test('a delayed sync cannot overwrite a newly confirmed duplicate policy',async()=>{
 const s=server(),rpc=s.rpc(randomUUID()),delay=delayRead(rpc,'duplicates')
 const a=await connect(delay.transport),b=await connect(rpc)
 const pending=a.sync()
 await delay.started
 await b.setDuplicates(true)
 delay.resume()
 assert.equal((await pending).duplicates,true)
 assert.equal((await b.snapshot()).duplicates,true)
})

test('a stale undo cannot erase a later grade, even if sync delivered undo first',async()=>{
 const {undoable}=await import('../src/engine.js')
 const a=event('rate',{card:'a',rating:3},epoch)
 const b=event('rate',{card:'a',rating:4,parent:a.id},epoch+601000)
 const undo=event('undo',{target:a.id},epoch+701000)
 const m=reconstruct(fixture(),[],[undo,b,a],epoch+801000)
 assert.deepEqual(m.accepted,[a,b])
 assert.equal(m.cards.get('a').reps,2)
 assert.equal(undoable(m,a.id),undefined)
 assert.equal(undoable(m,b.id),b)
 const reset=reconstruct(fixture(),[],[a,b,undo,event('undo',{target:b.id},epoch+702000)],epoch+803000)
 assert.equal(reset.cards.get('a').state,0)
})

test('duplicate preference persists separately from per-user display preferences',async()=>{
 const s=server(),a=await connect(s.rpc(randomUUID())),b=await connect(s.rpc(randomUUID()))
 assert.equal((await a.sync()).duplicates,false)
 await a.setDuplicates(true)
 assert.equal((await b.sync()).duplicates,true)
 s.disconnect()
 await assert.rejects(b.setDuplicates(false))
 assert.equal((await b.snapshot()).duplicates,true)
 s.reconnect()
 await b.setDuplicates(false)
 assert.equal((await a.sync()).duplicates,false)
})

test('incremental grades match cold replay including undo, lapse and queue totals',()=>{
 const m=reconstruct(fixture(),[],[],epoch)
 const events=[]
 for(const [i,rating] of [1,3,3,4,1,1,3].entries()){
   const e=event('rate',{card:'a',rating,parent:m.cards.get('a').head||null},epoch+i*601000)
   m.apply(e);events.push(e)
   const cold=reconstruct(fixture(),[],events,epoch)
   assert.deepEqual([...m.cards],[...cold.cards])
   assert.deepEqual(m.decks,cold.decks)
   assert.deepEqual(m.accepted,cold.accepted)
 }
})

test('user sync overlapping a grade flush sends just one event',async()=>{
 const s=server(),rpc=s.rpc(randomUUID())
 let writes=0
 const api=await connect(async(...args)=>{
   if(args[0]==='put')writes++
   return rpc(...args)
 })
 await api.sync()
 await api.record(event('rate',{rating:3,card:'a'},epoch))
 await Promise.all([api.flush(),api.sync(),api.flush()])
 assert.equal(writes,1)
 assert.equal((await api.snapshot()).pending,0)
})

test('interrupted media download resumes, including font files, without fetching cached assets',async()=>{
 const s=server(),rpc=s.rpc(randomUUID())
 const img=Buffer.from('mock image'),font=Buffer.from('mock font')
 const d=fixture()
 d.offline=[hash(img)]
 d.media={'_NotoSerifJP.otf':['font/otf',[[hash(font),0,font.length]]],'img':['image/jpeg',[[hash(img),0,img.length]]]}
 const root=gzipSync(JSON.stringify(d))
 for(const part of [root,img])s.files.set('study/v1/data/'+hash(part),part)
 s.files.set('study/v1/manifest',Buffer.from(JSON.stringify({root:[hash(root)],v:1,fsrs:7,cards:3,media:2})))
 const requests=[]
 const api=await connect(async(...args)=>{
    if(args[1]?.includes('/data/'))requests.push(args[1])
    return rpc(...args)
 })
 assert.equal((await api.sync()).offline.missing.length,2)
 await assert.rejects(api.offline(()=>{}),/verification/)
 assert.deepEqual((await api.snapshot()).offline.missing,[hash(font)])
 s.files.set('study/v1/data/'+hash(font),font)
 await api.offline(()=>{})
 assert.equal((await api.snapshot()).offline.missing.length,0)
 assert.equal(requests.filter(s=>s.endsWith(hash(img))).length,1)
 s.disconnect()
 assert.equal(await (await api.media({},'img')).text(),'mock image')
 assert.equal(await (await api.media({},'_NotoSerifJP.otf')).text(),'mock font')
})

test('a failed parallel flush waits for other writes before retrying',async()=>{
 const s=server(),rpc=s.rpc(randomUUID())
 let calls=0
 const api=await connect(async(...args)=>{
   if(args[0]==='put'){
     calls++
     if(calls===1)throw Error('offline')
     if(calls===2)await new Promise(ok=>setTimeout(ok,40))
   }
   return rpc(...args)
 })
 await api.record(event('rate',{rating:3,card:'a'},epoch))
 await api.record(event('rate',{rating:2,card:'b'},epoch+1))
 const first=assert.rejects(api.flush(),/offline/)
 await Promise.all([first,api.flush()])
 assert.equal(calls,3)
 assert.equal((await api.snapshot()).pending,0)
})

test('video without a separate ruby field keeps the marked occurrence',()=>{
 const c=noteCard({id:'a'.repeat(64),v:1,word:'橋',created:epoch,media:[],
   sentence:'橋と橋',fields:{Sentence:'橋と<b>橋</b>'}},blank())
 assert.equal(c.sentence,'橋と<b>橋</b>')
})

test('unbury is atomic, works offline and survives a second device sync with deck order',async()=>{
 const s=server(),user=randomUUID()
 let api=await connect(s.rpc(user))
 await api.sync()
 const hidden=['a','b'].map(card=>event('bury',{card},epoch))
 const visible=['a','b'].map(card=>event('bury',{card,value:false},epoch+1))
 await api.record(hidden)
 await api.flush()
 s.disconnect()
 await assert.rejects(api.record([visible[0],hidden[1]]))
 assert.equal((await api.snapshot()).pending,0)
 assert.equal((await api.snapshot()).events.length,2)
 await api.record(visible)
 await api.record(event('settings',{changes:{deckId:'mined',newMix:2}},epoch+2))
 api.close()
 api=await connect(s.rpc(user))
 assert.equal((await api.snapshot()).pending,3)
 s.reconnect()
 await api.sync()
 const b=await connect(s.rpc(randomUUID()))
 const data=await b.sync(), model=reconstruct(data.doc,data.notes,data.events,epoch+5)
 assert.equal(data.events.length,5)
 assert.equal(model.decks[0].options.newMix,2)
 assert.equal(queue(model,model.decks[0],epoch+5).fresh,2)
 assert.equal(queue(model,model.decks[0],epoch+5).buried,0)
})

test('Book Sync order is account-local, offline and applied to fresh cards before limits, never grades',async()=>{
 const s=server(),doc=fixture()
 doc.decks[0].options.newLimit=1
 s.publish(doc)
 const account=randomUUID()
 const store=await connect(s.rpc(account))
 const top=data=>{
   const m=reconstruct(data.doc,data.notes,data.events,epoch)
   return queue(m,m.decks[0],epoch).next[0]?.id
 }
 assert.equal(top(await store.sync()),'a')
 const key='study/v1/new-order'
 s.files.set(key,Buffer.from(JSON.stringify({v:1,deck:'mined',ids:['c','b','a']})))
 const sorted=await store.sync()
 assert.equal(top(sorted),'b')
 assert.equal(sorted.doc.cards[0].position,1)
 assert.equal(sorted.events.length,0)
 assert.equal(sorted.pending,0)
 s.disconnect()
 const reopen=await connect(s.rpc(account))
 assert.equal(top(await reopen.snapshot()),'b')
 const other=await connect(s.rpc(randomUUID()))
 assert.equal((await other.snapshot()).doc.newOrder,undefined)
 s.reconnect()
 s.files.set(key,Buffer.from('{'))
 assert.equal(top(await reopen.sync()),'b')
 s.files.delete(key)
 assert.equal(top(await store.sync()),'a')
 store.close();reopen.close();other.close()
})
test('priority leaves reviews and unrelated decks untouched and works for newly mined words',()=>{
 const doc=fixture()
 doc.cards[0].state=2
 doc.cards[0].reps=1
 doc.cards.push({id:'d',deckId:'mined',state:0,position:1,reps:1})
 const note={v:1,id:'b'.repeat(64),created:epoch,word:'閉める',fields:{},media:[]}
 const ranked=()=>queue(reconstruct(doc,[note],[],epoch),reconstruct(doc,[],[],epoch).decks[0],epoch).next.map(c=>c.id)
 const before=ranked()
 doc.newOrder={v:1,deck:'different',ids:['m-'+note.id,'a']}
 assert.deepEqual(ranked(),before)
 doc.newOrder.deck='mined'
 assert.deepEqual(ranked(),before.map(id=>id==='b'?'m-'+note.id:id==='m-'+note.id?'b':id))
})
test('one offline grade retires duplicate word priority immediately, across devices and until undo',async()=>{
 const s=server(),doc=fixture()
 doc.decks[0].name='Mining ig'
 doc.decks[0].options.newLimit=2
 doc.cards[0].word='ｶﾀ　ｶﾅ'
 s.publish(doc)
 const note={v:1,id:'a'.repeat(64),created:epoch,word:'カタカナ',deck:'Mining ig',media:[]}
 const ids=['a','m-'+note.id,'b']
 s.files.set('study/v1/notes/'+note.id,Buffer.from(JSON.stringify(note)))
 s.files.set('study/v1/new-order',Buffer.from(JSON.stringify({v:1,deck:'mined',ids})))
 const first=await connect(s.rpc(randomUUID())),second=await connect(s.rpc(randomUUID()))
 const replay=data=>reconstruct(data.doc,data.notes,data.events,epoch+2)
 const upcoming=m=>queue(m,m.decks[0],epoch+2).next.map(c=>c.id)
 const model=replay(await first.sync())
 assert.deepEqual(upcoming(model),ids.slice(0,2))
 s.disconnect()
 const grade=event('rate',{card:'a',rating:4},epoch)
 await first.record(grade)
 model.apply(grade)
 assert.deepEqual(upcoming(model),['b'])
 assert.equal(model.cards.get(ids[1]).reps,0)
 assert.deepEqual(upcoming(replay(await first.snapshot())),['b'])
 s.reconnect()
 await first.sync()
 assert.deepEqual(upcoming(replay(await second.sync())),['b'])
 await first.record(event('undo',{target:grade.id},epoch+1))
 await first.sync()
 assert.deepEqual(upcoming(replay(await second.sync())),ids.slice(0,2))
 first.close();second.close()
})
test('priority checks imported history and accepted grades in the ranked deck only',()=>{
 const doc=fixture()
 doc.decks.push({id:'other',name:'Other',options:{rollover:4}})
 doc.cards.push(
   {id:'d',word:'音',deckId:'mined',state:2,reps:2,due:epoch+10000,suspended:true},
   {id:'e',word:'日',deckId:'other',state:2,reps:2,due:epoch+10000},
   {id:'f',word:'水',deckId:'mined',state:0,reps:0,lapses:1,position:0})
 doc.newOrder={v:1,deck:'mined',ids:['a','b','f']}
 const stale=event('rate',{card:'b',rating:4,parent:'missing'},epoch)
 const m=reconstruct(doc,[],[stale],epoch)
 assert.deepEqual(m.conflicts,[stale])
 assert.deepEqual(queue(m,m.decks[0],epoch).next.map(c=>c.id),['f','b','a'])
})
test('stalled ranking request preserves cached ranks and never holds required sync until transport timeout',{timeout:5000},async()=>{
 const s=server(),rpc=s.rpc(randomUUID()),key='study/v1/new-order'
 const first=await connect(rpc)
 s.files.set(key,Buffer.from(JSON.stringify({v:1,deck:'mined',ids:['b']})))
 await first.sync()
 first.close()
 s.files.set(key,Buffer.from(JSON.stringify({v:1,deck:'mined',ids:['a']})))
 let reads=0
 const delay=delayRead(rpc,'new-order')
 const store=await connect((...args)=>{
   if(args[1]===key)reads++
   return delay.transport(...args)
 })
 const pending=store.sync()
 await delay.started
 const concurrent=store.sync()
 for(const result of await Promise.all([pending,concurrent]))assert.deepEqual(result.doc.newOrder.ids,['b'])
 assert.equal(reads,1)
 delay.resume()
 for(let i=0;i<20&&(await store.snapshot()).doc.newOrder.ids[0]!=='a';i++)await new Promise(r=>setTimeout(r,10))
 assert.deepEqual((await store.snapshot()).doc.newOrder.ids,['a'])
 store.close()
})
test('unseen suspended or buried cards become eligible only when live',()=>{
 const doc=fixture()
 doc.cards[2].position=5
 doc.newOrder={v:1,deck:'mined',ids:['c']}
 const m=reconstruct(doc,[],[],epoch)
 const top=t=>queue(m,m.decks[0],t).next[0].id
 assert.equal(top(epoch),'a')
 m.apply(event('suspend',{card:'c',value:false},epoch))
 assert.equal(top(epoch),'c')
 m.apply(event('bury',{card:'c'},epoch))
 assert.equal(top(epoch),'a')
 assert.equal(top(epoch+86400000),'c')
})
