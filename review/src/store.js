import {openDB} from 'idb'
import {gunzipSync,strFromU8} from 'fflate'
import {blank,noteCard} from './engine.js'

const pending=new Map()
const prefix='study/v1/'
const android=globalThis.SeiunCards
if(android)android.onmessage=e=>{
 const {id,result,error}=JSON.parse(e.data), request=pending.get(id)
 if(!request)return
 pending.delete(id)
 if(error)request.reject(Error('Book Sync unavailable'))
 else request.resolve(result)
}

export async function request(op,key='',value='',account){
 const payload={op,key,value}
 if(android)return new Promise((resolve,reject)=>{
   const id=crypto.randomUUID()
   pending.set(id,{resolve,reject})
   android.postMessage(JSON.stringify({...payload,id}))
   setTimeout(()=>{if(pending.delete(id))reject(Error('Request timed out'))},90000)
 })
 const handler=globalThis.webkit?.messageHandlers?.study
 if(handler)return handler.postMessage(payload)
 const response=await fetch('/rpc',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({...payload,account})})
 if(!response.ok)throw Error('Book Sync unavailable')
 return response.json()
}
function bytes(base64){
 if(typeof base64!=='string')throw Error('Missing data')
 if(Uint8Array.fromBase64)return Uint8Array.fromBase64(base64)
 const s=atob(base64), b=new Uint8Array(s.length)
 for(let i=0;i<s.length;i++)b[i]=s.charCodeAt(i)
 return b
}
async function sha(data){
 return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256',data)),n=>n.toString(16).padStart(2,'0')).join('')
}
// Don't release the sync guard while a sibling request can still write to the cache.
async function finishAll(tasks){
 const results=await Promise.allSettled(tasks)
 const failure=results.find(r=>r.status==='rejected')
 if(failure)throw failure.reason
 return results.map(r=>r.value)
}
async function each(entries,fn,workers=4,checkConnection){
 let next=0,failure
 async function worker(){
    try{while(next<entries.length)await fn(entries[next++])}
    catch(error){failure??=error||Error('Sync interrupted')}
 }
 // Wait for all writes before returning. If every worker hit a bad record,
 // probe a small unrelated key before continuing past that cluster. A full
 // outage still costs at most one batch and a single probe.
 while(next<entries.length){
    await Promise.all(Array.from({length:workers},worker))
    if(next===entries.length||!checkConnection)break
    try{await checkConnection()}catch{break}
 }
 if(failure)throw failure
}
export async function connect(transport=request){
 const account=await transport('identity')
 let responses=0
 const rpc=async(op,key,value)=>{
   const result=await transport(op,key,value,account)
   responses++
   return result
 }
 if(!account||typeof account!=='string')throw Error('Book Sync is not set up')
 const db=await openDB('seiun-cards-'+account,1,{upgrade(db){
   for(const name of ['meta','data','events','outbox','notes','attachments','etags'])db.createObjectStore(name)
 }})
 const loading=new Map()
 async function get(key){
   const body=await rpc('get',prefix+key)
   return body==null?null:bytes(body)
 }
 const checkConnection=()=>get('duplicates')
 async function chunk(hash){
   if(!/^[0-9a-f]{64}$/.test(hash))throw Error('Invalid file reference')
   const local=await db.get('data',hash)
   if(local)return local
   if(loading.has(hash))return loading.get(hash)
   const fetchChunk=(async()=>{
     const raw=await get('data/'+hash)
     if(!raw||await sha(raw)!==hash)throw Error('File verification failed')
     await db.put('data',raw,hash)
     return raw
   })()
   loading.set(hash,fetchChunk)
   try{return await fetchChunk}finally{loading.delete(hash)}
 }
 let doc,version
 // Read the version and collection together. Another tab may have changed both.
 async function readCollection(){
   const tx=db.transaction('meta')
   const cached=await tx.store.get('version')
   if(!doc||cached!==version){
      doc=await tx.store.get('collection')
      version=cached
   }
   return cached
 }
 await readCollection()
 const syncRoot=async()=>{
   const previous=await readCollection()
   const body=await get('manifest')
   if(!body){
      if(doc)throw Error('Waiting for collection')
      return
   }
   const m=JSON.parse(strFromU8(body))
   if(m.v!==1||m.fsrs!==7||!Array.isArray(m.root)||m.root.length>256)throw Error('Invalid manifest')
   const next=m.root.join('/')
   if(doc&&version===next)return
   const files=await finishAll(m.root.map(chunk))
   const compressed=new Uint8Array(files.reduce((n,v)=>n+v.length,0))
   let pos=0
   for(const f of files){compressed.set(f,pos);pos+=f.length}
   const loaded=JSON.parse(strFromU8(gunzipSync(compressed)))
   if(loaded.cards.length!==m.cards||loaded.decks.length===0||Object.keys(loaded.media).length!==m.media)throw Error('Invalid collection')
   const tx=db.transaction('meta','readwrite')
   // A manifest or chunk response may predate a concurrent tab's installation.
   if(await tx.store.get('version')!==previous)return readCollection()
   await tx.store.put(loaded,'collection')
   await tx.store.put(next,'version')
   await tx.done
   doc=loaded
   version=next
 }
 async function pull(type){
    const path=prefix+type+'/'
    // Server time, never the local clock. Overlap captures simultaneous writes.
    // Periodically reconcile the complete listing to catch a late concurrent insert.
    const cursor=await db.get('meta','cursor/'+type)
    const full=!cursor || Date.now()-cursor.fullAt>86400000 || Date.now()<cursor.fullAt
    const keys=await rpc('list',path,full?'':cursor.since)
    if(keys.length===0)return
    const tx=db.transaction('etags')
    const tags=await Promise.all(keys.map(r=>tx.store.get(r.key)))
    const changes=keys.filter((r,i)=>r.key.startsWith(path)&&tags[i]!==r.etag)
    await each(changes,async({key,etag})=>{
       const id=key.slice(path.length)
       const data=await get(key.slice(prefix.length))
       if(!data||'sha256:'+await sha(data)!==etag)throw Error('Changed during sync')
       const record=JSON.parse(strFromU8(data))
       if(record.id!==id||record.v!==1)throw Error('Wrong record')
       let attachments
       if(type==='notes'){
         noteCard(record,doc||blank())
         attachments=record.media
         record.media=attachments.map(({name,mime})=>({name,mime}))
       }else if(!Number.isSafeInteger(record.time))throw Error('Invalid review')
       const tx=db.transaction([type,'attachments','etags'],'readwrite')
       // A rejected upload may have an occupied remote key. Never replace
       // the grade the user gave locally, even after restarting offline.
       const records=tx.objectStore(type)
       const existing=type==='events'&&await records.get(id)
       if(existing&&JSON.stringify(existing)!==JSON.stringify(record))throw Error('Conflicting review')
       if(attachments)await tx.objectStore('attachments').put(attachments,id)
       if(!existing)await records.put(record,id)
       await tx.objectStore('etags').put(etag,key)
       await tx.done
    },4,checkConnection)
    // Move the cursor only after all changed entries were verified and persisted.
    const timestamps=keys.map(r=>Date.parse(r.lastModified)).filter(Number.isFinite)
    if(timestamps.length===keys.length){
      const end=timestamps.reduce((a,b)=>Math.max(a,b),0)
      await db.put('meta',{since:new Date(end-60000).toISOString(),fullAt:full?Date.now():cursor.fullAt},'cursor/'+type)
    }
 }
 async function record(e){
   const tx=db.transaction(['events','outbox'],'readwrite',{durability:'strict'})
   // Unbury a deck in one durable transaction, using the existing per-card event format.
   const writes=[tx.done]
   for(const item of Array.isArray(e)?e:[e]){
      writes.push(tx.objectStore('events').add(item,item.id),tx.objectStore('outbox').add(item,item.id))
   }
   await Promise.all(writes)
 }
 // Explicit sync and an automatic grade upload can overlap. Read the outbox
 // only after the prior delivery commits, so the same event is never sent twice.
 let delivery=Promise.resolve()
 function flush(){
    const result=delivery.then(send)
    delivery=result.catch(()=>{})
    return result
 }
 async function send(){
    const queue=await db.getAll('outbox')
    await each(queue,async e=>{
      const key=prefix+'events/'+e.id,value=JSON.stringify(e)
      if(!await rpc('put',key,value))throw Error('Review not confirmed')
      const etag='sha256:'+await sha(new TextEncoder().encode(value))
      const tx=db.transaction(['etags','outbox'],'readwrite')
      await tx.objectStore('etags').put(etag,key)
      await tx.objectStore('outbox').delete(e.id)
      await tx.done
    },4,checkConnection)
 }
 async function media(card,name){
    if(card.id?.startsWith('m-')){
      const list=await db.get('attachments',card.id.slice(2))
      const file=list?.find(f=>f.name===name)
      if(file)return new Blob([bytes(file.data)],{type:file.mime})
    }
    const entry=doc?.media?.[name]
    if(!Array.isArray(entry))throw Error('No matching file')
    const [mime,parts]=entry
    const partsData=await Promise.all(parts.map(async ([hash,start,length])=>(await chunk(hash)).subarray(start,start+length)))
    return new Blob(partsData,{type:mime})
 }
 const readDuplicates=async()=>{
   const body=await get('duplicates')
   if(body==null)return false
   const enabled=JSON.parse(strFromU8(body))
   if(typeof enabled!=='boolean')throw Error('Invalid setting')
   return enabled
 }
 async function syncDuplicates(){
   const previous=await db.get('meta','duplicates')
   const enabled=await readDuplicates()
   if(previous===enabled)return
   // A confirmed change made during the read takes precedence over its stale reply.
   const tx=db.transaction('meta','readwrite')
   if(await tx.store.get('duplicates')===previous)await tx.store.put(enabled,'duplicates')
   await tx.done
 }
 async function setDuplicates(enabled){
   if(typeof enabled!=='boolean'||!await rpc('put',prefix+'duplicates',JSON.stringify(enabled)))throw Error('Setting not saved')
   if(await readDuplicates()!==enabled)throw Error('Setting changed')
   await db.put('meta',enabled,'duplicates')
 }
 // Read keys only. Repeated syncs must not deserialize the entire media cache.
 async function offlineFiles(){
   const current=version
   const hashes=new Set(doc?.offline||[])
   for(const [hash] of doc?.media?.['_NotoSerifJP.otf']?.[1]||[])hashes.add(hash)
   const total=hashes.size
   if(total)for(const key of await db.getAllKeys('data'))hashes.delete(key)
   return {version:current,total,missing:[...hashes]}
 }
 // Optional, read-only server order. Never stall grading on malformed ranking data.
 let loadingOrder
 async function syncOrder(){
   // Bound only the wait, not the optional download. A slow connection can
   // still populate the next snapshot. Concurrent refreshes share the read.
   loadingOrder??=refreshOrder().catch(()=>{}).finally(()=>{loadingOrder=null})
   let timeout
   try{
     await Promise.race([loadingOrder,new Promise(resolve=>{timeout=setTimeout(resolve,1500)})])
   }finally{clearTimeout(timeout)}
 }
 async function refreshOrder(){
   const previous=await db.get('meta','newOrder')
   let order
   const raw=await get('new-order')
   if(raw){
     if(raw.length>512*1024)return
     order=JSON.parse(strFromU8(raw))
     if(order.v!==1||typeof order.deck!=='string'||!Array.isArray(order.ids)||
        order.ids.some(id=>typeof id!=='string'||id.length>80)||new Set(order.ids).size!==order.ids.length)return
   }
   const equal=(a,b)=>JSON.stringify(a)===JSON.stringify(b)
   if(equal(previous,order))return
   const tx=db.transaction('meta','readwrite')
   if(equal(await tx.store.get('newOrder'),previous)){
     if(order)await tx.store.put(order,'newOrder')
     else await tx.store.delete('newOrder')
   }
   await tx.done
 }
 const pendingCount=()=>db.count('outbox')
 async function snapshot(){
    await readCollection()
    const collection=doc||blank()
    const tx=db.transaction(['meta','notes','events','outbox'])
    const meta=tx.objectStore('meta')
    const [newOrder,duplicates,lastSync,notes,events,pending,offline]=await Promise.all([
       meta.get('newOrder'),meta.get('duplicates'),meta.get('lastSync'),
       tx.objectStore('notes').getAll(),tx.objectStore('events').getAll(),
       tx.objectStore('outbox').count(),offlineFiles()
    ])
    return {offline,duplicates:duplicates===true,lastSync:lastSync??0,
       doc:newOrder?{...collection,newOrder}:collection,notes,events,pending}
 }
 return {record,flush,snapshot,pendingCount,media,setDuplicates,close:()=>db.close(),async sync(){
    const before=responses
    try{
       // Upload first to avoid re-downloading our own grades. A write failure
       // must not prevent us from receiving changes from another device.
       const [upload]=await Promise.allSettled([flush()])
       const [root]=await Promise.allSettled([syncRoot()])
       if(root.status==='rejected'){
          // Pull against the last verified deck if only the collection is
          // unavailable. Probe once before fanning out during an outage.
          if(!doc)throw root.reason
          if(responses===before)await checkConnection()
       }
       await finishAll([pull('notes'),pull('events'),syncDuplicates(),syncOrder()])
       if(root.status==='rejected')throw root.reason
       if(upload.status==='rejected')throw upload.reason
       // Another grade may have been recorded while the downloads ran.
       const tx=db.transaction(['meta','outbox'],'readwrite')
       if(!await tx.objectStore('outbox').count())await tx.objectStore('meta').put(Date.now(),'lastSync')
       await tx.done
       return await snapshot()
    }catch(error){
       if(responses===before)throw error
       throw Object.assign(Error(error?.message||'Sync incomplete',{cause:error}),{partial:true})
    }
 },async offline(onProgress,isCurrent=()=>true){
    const {total,missing,version:target}=await offlineFiles()
    const active=()=>version===target&&isCurrent()
    if(!active())return
    let n=total-missing.length
    onProgress(n,total)
    await each(missing,async hash=>{
      if(!active())return
      await chunk(hash)
      if(active())onProgress(++n,total)
    },3,()=>active()&&checkConnection())
 }}
}
