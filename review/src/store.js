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
async function each(entries,fn,workers=4){
 const iterator=entries.values()
 // Keep the delivery lock until all in-flight writes settle, even when one fails.
 let failure
 await Promise.all(Array.from({length:workers},async()=>{
   try{for(const e of iterator){if(failure)return;await fn(e)}}
   catch(error){failure??=error||Error('Sync interrupted')}
 }))
 if(failure)throw failure
}
export async function connect(transport=request){
 const account=await transport('identity')
 const rpc=(op,key,value)=>transport(op,key,value,account)
 if(!account||typeof account!=='string')throw Error('Book Sync is not set up')
 const db=await openDB('seiun-cards-'+account,1,{upgrade(db){
   for(const name of ['meta','data','events','outbox','notes','attachments','etags'])db.createObjectStore(name)
 }})
 const loading=new Map()
 async function get(key){
   const body=await rpc('get',prefix+key)
   return body==null?null:bytes(body)
 }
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
       if(attachments)await tx.objectStore('attachments').put(attachments,id)
       await tx.objectStore(type).put(record,id)
       await tx.objectStore('etags').put(etag,key)
       await tx.done
    })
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
    })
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
   const hashes=new Set(doc?.offline||[])
   for(const [hash] of doc?.media?.['_NotoSerifJP.otf']?.[1]||[])hashes.add(hash)
   const total=hashes.size
   if(total)for(const key of await db.getAllKeys('data'))hashes.delete(key)
   return {total,missing:[...hashes]}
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
 async function snapshot(){
    await readCollection()
    const newOrder=await db.get('meta','newOrder')
    return {offline:await offlineFiles(),duplicates:(await db.get('meta','duplicates'))===true,doc:newOrder?{...(doc||blank()),newOrder}:(doc||blank()),notes:await db.getAll('notes'),events:await db.getAll('events'),pending:await db.count('outbox')}
 }
 return {record,flush,snapshot,media,setDuplicates,close:()=>db.close(),async sync(){
    await flush()
    await syncRoot()
    await finishAll([pull('notes'),pull('events'),syncDuplicates(),syncOrder()])
    return snapshot()
 },async offline(onProgress){
    const {total,missing}=await offlineFiles()
    let n=total-missing.length,failed
    onProgress(n,total)
    await each(missing,async hash=>{
      if(failed)return
      try{await chunk(hash);onProgress(++n,total)}
      catch(error){failed=error}
    },3)
    if(failed)throw failed
 }}
}
