import {test} from 'node:test'
import assert from 'node:assert/strict'
import {createHash,randomUUID} from 'node:crypto'
import 'fake-indexeddb/auto'
import {connect} from '../src/store.js'

const path='study/v1/events/'
const grade=i=>({v:1,type:'rate',id:'aaaaaaaa-aaaa-4aaa-8000-'+String(i).padStart(12,'0'),
   time:1800000000000+i,card:'card-'+i,rating:3})
const grades=n=>Array.from({length:n},(_,i)=>grade(i))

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
