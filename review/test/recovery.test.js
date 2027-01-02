import {test} from 'node:test'
import assert from 'node:assert/strict'
import {createHash,randomUUID} from 'node:crypto'
import {gzipSync} from 'node:zlib'
import 'fake-indexeddb/auto'
import {blank} from '../src/engine.js'
import {connect} from '../src/store.js'

const path='study/v1/events/'
const grade=i=>({v:1,type:'rate',id:'aaaaaaaa-aaaa-4aaa-8000-'+String(i).padStart(12,'0'),
   time:1800000000000+i,card:'card-'+i,rating:3})
const grades=n=>Array.from({length:n},(_,i)=>grade(i))
const hash=value=>createHash('sha256').update(value).digest('hex')
const dataPath='study/v1/data/'
function publish(files,media=[]){
 const offline=media.map(hash)
 media.forEach((value,i)=>files.set(dataPath+offline[i],value))
 const root=gzipSync(JSON.stringify({...blank(),offline}))
 const version=hash(root)
 files.set(dataPath+version,root)
 files.set('study/v1/manifest',JSON.stringify({v:1,fsrs:7,root:[version],cards:0,media:0}))
 return version
}

function account(){
 const id=randomUUID(),files=new Map(),writes=[]
 const remote=e=>files.set(path+e.id,JSON.stringify(e))
 const transport=async(op,key,value)=>{
   if(op==='identity')return id
   if(op==='get')return files.has(key)?Buffer.from(files.get(key)).toString('base64'):null
   if(op==='list')return [...files].filter(([k])=>k.startsWith(key)).map(([key,data])=>({
      key,etag:'sha256:'+createHash('sha256').update(data).digest('hex'),lastModified:'2027-01-01T12:00:00.000Z'
   }))
   if(op==='put'){
      writes.push(key)
      if(files.has(key)&&files.get(key)!==value)throw Error('Conflict')
      files.set(key,value)
      return true
   }
   throw Error('Unexpected operation')
 }
 return {transport,remote,files,writes}
}

test('a failed collection refresh still receives new grades, notes and preferences on the cached deck',async t=>{
 const {transport,files,remote}=account()
 let rejectManifest=false
 const api=await connect(async(op,key,...args)=>{
   if(rejectManifest&&key==='study/v1/manifest')throw Error('Manifest unavailable')
   return transport(op,key,...args)
 })
 t.mock.timers.enable({apis:['Date'],now:1800000000000})
 const version=publish(files)
 const first=await api.sync()
 assert.equal(first.offline.version,version)
 t.mock.timers.tick(60000)
 remote(grade(1))
 const note={v:1,id:'c'.repeat(64),created:1800000000010,word:'橋',media:[]}
 files.set('study/v1/notes/'+note.id,JSON.stringify(note))
 files.set('study/v1/duplicates','true')
 rejectManifest=true
 await assert.rejects(api.sync(),{partial:true,message:'Manifest unavailable'})
 const cached=await api.snapshot()
 assert.deepEqual(cached.events,[grade(1)])
 assert.deepEqual(cached.notes,[note])
 assert.equal(cached.duplicates,true)
 assert.equal(cached.lastSync,first.lastSync)
 assert.equal(cached.offline.version,version)
 rejectManifest=false
 const changed=publish(files,['audio'])
 files.set(dataPath+changed,'corrupt')
 remote(grade(2))
 await assert.rejects(api.sync(),{partial:true,message:'File verification failed'})
 const stillCached=await api.snapshot()
 assert.equal(stillCached.offline.version,version)
 assert.equal(stillCached.lastSync,first.lastSync)
 assert.deepEqual(stillCached.events,[grade(1),grade(2)])
 publish(files,['audio'])
 assert.equal((await api.sync()).offline.version,changed)
 api.close()
})

test('a failed first collection is never used to pull records and total outage costs at most one probe',async()=>{
 const {transport,files,remote}=account()
 let outage=false
 const calls=[]
 const api=await connect(async(op,key,...args)=>{
   if(key)calls.push(key)
   if(outage)throw Error('Offline')
   return transport(op,key,...args)
 })
 files.set('study/v1/manifest','{}')
 remote(grade(0))
 await assert.rejects(api.sync(),/Invalid manifest/)
 assert.deepEqual(calls,['study/v1/manifest'])
 assert.deepEqual((await api.snapshot()).events,[])
 publish(files)
 await api.sync()
 calls.length=0
 outage=true
 await assert.rejects(api.sync(),e=>!e.partial)
 assert.ok(calls.length<=2)
 api.close()
})

test('offline media finishes healthy chunks after a cluster of failures and retries only missing files',async()=>{
 const {transport,files}=account(),calls=[]
 const media=Array.from({length:12},(_,i)=>'audio-'+i)
 const bad=media.slice(0,7)
 publish(files,media)
 for(const value of bad)files.delete(dataPath+hash(value))
 const api=await connect(async(op,key,value)=>{
   if(key?.startsWith(dataPath))calls.push(key)
   return transport(op,key,value)
 })
 await api.sync()
 const progress=[]
 await assert.rejects(api.offline(n=>progress.push(n)),/verification/)
 assert.deepEqual(progress,[0,1,2,3,4,5])
 assert.deepEqual((await api.snapshot()).offline.missing,bad.map(hash))
 calls.length=0
 for(const value of bad)files.set(dataPath+hash(value),value)
 await api.offline(()=>{})
 assert.deepEqual(calls.sort(),bad.map(value=>dataPath+hash(value)).sort())
 assert.deepEqual((await api.snapshot()).offline.missing,[])
 api.close()
})

test('obsolete downloads only finish in-flight chunks and never report stale progress',async()=>{
 const {transport,files}=account(),progress=[]
 publish(files,Array.from({length:15},(_,i)=>'asset-'+i))
 let current=true,requests=0
 const api=await connect(async(op,key,value)=>{
   if(key?.startsWith(dataPath))requests++
   return transport(op,key,value)
 })
 await api.sync()
 requests=0
 await api.offline(n=>{progress.push(n);if(n===1)current=false},()=>current)
 assert.deepEqual(progress,[0,1])
 assert.ok(requests<=3)
 const missing=(await api.snapshot()).offline.missing
 assert.equal(missing.length,15-requests)
 api.close()
})

test('last successful sync survives restart and never advances on partial downloads or pending uploads',async t=>{
 const {transport,remote}=account()
 let rejectUploads=false
 const open=()=>connect(async(op,...args)=>{
   if(op==='put'&&rejectUploads)throw Error('Rejected')
   return transport(op,...args)
 })
 const first=await open()
 const start=Date.parse('2027-01-02T12:00:00.000Z')
 t.mock.timers.enable({apis:['Date'],now:start})
 assert.equal((await first.snapshot()).lastSync,0)
 assert.equal((await first.sync()).lastSync,start)
 first.close()
 const api=await open()
 t.mock.timers.tick(60000)
 remote({...grade(1),time:null})
 await assert.rejects(api.sync(),{partial:true})
 assert.equal((await api.snapshot()).lastSync,start)
 remote(grade(1))
 await api.record(grade(2))
 rejectUploads=true
 await assert.rejects(api.sync(),{partial:true})
 assert.equal((await api.snapshot()).lastSync,start)
 rejectUploads=false
 assert.equal((await api.sync()).lastSync,start+60000)
 api.close()
})

test('a grade added during a pull cannot be reported as synced',async()=>{
 const {transport}=account()
 let grading=true
 const api=await connect(async(op,...args)=>{
   if(op==='get'&&args[0]==='study/v1/manifest'&&grading){
      grading=false
      await api.record(grade(1))
   }
   return transport(op,...args)
 })
 const data=await api.sync()
 assert.equal(data.pending,1)
 assert.deepEqual(data.events,[grade(1)])
 assert.equal(data.lastSync,0)
 assert.ok((await api.sync()).lastSync>0)
 api.close()
})

test('a rejected grade stays local without starving later uploads or other devices’ grades',async()=>{
 const {transport,remote,files}=account()
 const local=grades(12),other=grade(15)
 remote(other)
 const api=await connect(async(op,key,value)=>{
   if(op==='put'&&key===path+local[0].id)throw Error('Rejected')
   return transport(op,key,value)
 })
 await api.record(local)
 await assert.rejects(api.sync(),{partial:true,message:'Rejected'})
 assert.equal(await api.pendingCount(),1)
 assert.equal(files.size,12)
 assert.deepEqual((await api.snapshot()).events,[...local,other])
 api.close()
 const retry=await connect(transport)
 assert.equal(await retry.pendingCount(),1)
 assert.equal((await retry.sync()).pending,0)
 assert.equal(files.size,13)
 retry.close()
})

test('an unreachable server leaves the queue intact without a request per grade',async()=>{
 const {transport}=account()
 let attempts=0
 const api=await connect(async(op,key)=>{
   if(op==='identity')return transport(op)
   if(op==='put')attempts++
   throw Error('Offline')
 })
 await api.record(grades(40))
 await assert.rejects(api.sync(),e=>!e.partial&&e.message==='Offline')
 assert.ok(attempts<=4)
 assert.equal(await api.pendingCount(),40)
 api.close()
})

test('a conflicting remote copy never replaces a pending local grade',async()=>{
 const {transport,remote,files}=account(),api=await connect(transport)
 const original=grade(1)
 await api.record(original)
 remote({...original,rating:1})
 remote(grade(2))
 await assert.rejects(api.sync(),{partial:true})
 assert.deepEqual((await api.snapshot()).events,[original,grade(2)])
 assert.equal(await api.pendingCount(),1)
 assert.equal(JSON.parse(files.get(path+original.id)).rating,1)
 api.close()
})

test('lost acknowledgement keeps the original ID for a safe retry after restart',async()=>{
 const {transport,writes,files}=account()
 const api=await connect(async(...args)=>{
   const result=await transport(...args)
   if(args[0]==='put')throw Error('Response lost')
   return result
 })
 await api.record(grade(1))
 await assert.rejects(api.sync(),{partial:true})
 assert.equal(await api.pendingCount(),1)
 api.close()
 const retry=await connect(transport),data=await retry.sync()
 assert.equal(data.pending,0)
 assert.deepEqual(data.events,[grade(1)])
 assert.deepEqual(writes,[path+grade(1).id,path+grade(1).id])
 assert.equal(files.size,1)
 retry.close()
})

test('consecutive corrupt events do not hide later reviews and remain eligible for repair',async()=>{
 const {transport,remote}=account(),api=await connect(transport)
 const all=grades(12)
 all.forEach(remote)
 all.slice(0,9).forEach(e=>remote({...e,time:null}))
 await assert.rejects(api.sync(),{partial:true,message:'Invalid review'})
 assert.deepEqual((await api.snapshot()).events,all.slice(9))
 all.forEach(remote)
 assert.deepEqual((await api.sync()).events,all)
 api.close()
})

test('consecutive rejected uploads cannot starve later valid answers',async()=>{
 const {transport,files}=account()
 const local=grades(13),bad=new Set(local.slice(0,9).map(e=>path+e.id))
 const api=await connect(async(op,key,value)=>{
   if(op==='put'&&bad.has(key))throw Error('Rejected')
   return transport(op,key,value)
 })
 await api.record(local)
 await assert.rejects(api.sync(),{partial:true})
 assert.equal(await api.pendingCount(),9)
 assert.deepEqual([...files.keys()].sort(),local.slice(9).map(e=>path+e.id))
 bad.clear()
 assert.equal((await api.sync()).pending,0)
 assert.equal(files.size,13)
 api.close()
})
