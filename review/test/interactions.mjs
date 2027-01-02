import {after,test} from 'node:test'
import assert from 'node:assert/strict'
import {createHash,randomUUID} from 'node:crypto'
import {readFileSync} from 'node:fs'
import {gzipSync} from 'node:zlib'
import {chromium} from 'playwright-core'

const html=readFileSync(new URL('../dist/study.html',import.meta.url))
const hash=b=>createHash('sha256').update(b).digest('hex')
const noon=Date.UTC(2027,0,15,12),day=86400000
const browser=await chromium.launch({channel:'chrome',headless:true,args:['--mute-audio','--disable-background-networking']})
after(()=>browser.close())

async function review(t,count=2,{decks=[{id:'d',name:'Japanese',options:{}}],put,get}={}){
 const page=await browser.newPage({viewport:{width:390,height:844},locale:'en-US',timezoneId:'UTC',serviceWorkers:'block'})
 const errors=[],failedReads=[]
 page.setDefaultTimeout(5000)
 page.on('pageerror',e=>errors.push(e.message))
 t.after(async()=>{
   await page.close()
   assert.deepEqual(errors,[])
 })
 const cards=Array.from({length:count},(_,i)=>({id:String(i+1),word:['月','火'][i]??'カード'+i,deckId:'d',position:i,due:0,state:0}))
 const root=gzipSync(JSON.stringify({v:1,cards,decks,media:{},offline:[]}))
 const files=new Map([['data/'+hash(root),root],['manifest',Buffer.from(JSON.stringify({root:[hash(root)],cards:count,v:1,fsrs:7,media:0}))]])
 await page.route('**/*',async route=>{
   const req=route.request()
   if(req.url()==='https://study.local/')return route.fulfill({contentType:'text/html',body:html})
   if(req.url()!=='https://study.local/rpc'){errors.push('Unexpected request');return route.abort()}
   const {op,key,value}=req.postDataJSON(),name=key.replace(/^study\/v1\//,'')
   let result
   if(op==='identity')result='interactions'
   if(op==='get'){
     if(get)await get(name)
     if(name.startsWith('notes/')){
       failedReads.push(name)
       return route.fulfill({status:503,body:''})
     }
     result=files.get(name)?.toString('base64')??null
   }
   if(op==='list')result=[...files].filter(([k])=>k.startsWith(name)).map(([k,b])=>({key:'study/v1/'+k,etag:'sha256:'+hash(b)}))
   if(op==='put'){
     if(put&&!await put(name))return route.fulfill({status:503,body:''})
     files.set(name,Buffer.from(value));result=true
   }
   return route.fulfill({contentType:'application/json',body:JSON.stringify(result)})
 })
 await page.addInitScript(time=>{
   const start=performance.now()
   Date.now=()=>Math.floor(time+performance.now()-start)
 },noon)
 await page.goto('https://study.local/')
 await page.getByText('Ready offline',{exact:true}).waitFor()
 // Inspect durable events even when a failed refresh prevents an upload.
 await page.evaluate(()=>new Promise((resolve,reject)=>{
   const open=indexedDB.open('seiun-cards-interactions')
   open.onerror=()=>reject(open.error)
   open.onsuccess=()=>{window.testDB=open.result;resolve()}
 }))
 const events=()=>page.evaluate(()=>new Promise((resolve,reject)=>{
   const request=window.testDB.transaction('events').objectStore('events').getAll()
   request.onsuccess=()=>resolve(request.result)
   request.onerror=()=>reject(request.error)
 }))
 const tap=name=>page.getByRole('button',{name,exact:true}).click()
 const press=key=>page.keyboard.press(key)
 const question=async word=>assert.equal(await page.locator('.question .word').innerText(),word)
 const sync=async()=>{
   await tap('Sync')
   await page.waitForFunction(()=>!document.getElementById('sync').disabled)
 }
 await tap('Study now')
 await question('月')
 return {page,tap,press,question,sync,events,files,failedReads}
}

test('a physical double-click reveals the answer without grading it',async t=>{
 const {page,question,events}=await review(t)
 const box=await page.getByRole('button',{name:'Show answer'}).boundingBox()
 const x=box.x+box.width*.875,y=box.y+box.height/2
 await page.waitForTimeout(275)
 await page.mouse.dblclick(x,y)
 await page.waitForTimeout(275)
 assert.equal(await page.locator('.answer .word').innerText(),'月')
 assert.deepEqual(await events(),[])
 // The same coordinates now fall on Easy.
 await page.mouse.click(x,y)
 await question('火')
 assert.deepEqual((await events()).map(e=>[e.type,e.card,e.rating]),[['rate','1',4]])
})

for(const action of ['rate','bury','suspend']){
 test('Back during a pending '+action+' save refreshes counts and the next question',async t=>{
   const {page,tap,press,question,events}=await review(t)
   if(action==='rate')await press('Space')
   // A real competing transaction holds the outbox lock until the user navigates.
   await page.evaluate(()=>{
     const store=window.testDB.transaction('outbox','readwrite').objectStore('outbox')
     let hold=true
     const keepAlive=()=>{if(hold)store.count().onsuccess=keepAlive}
     window.releaseSave=()=>{hold=false}
     keepAlive()
   })
   if(action==='rate')await press('4')
   else await tap(action==='bury'?'Bury':'Suspend')
   await tap('Back')
   assert.equal(await page.locator('.overview .new').innerText(),'2')
   await page.evaluate(()=>window.releaseSave())
   await page.waitForFunction(()=>document.querySelector('.overview .new')?.textContent==='1')
   await tap('Study now')
   await question('火')
   await press('Space')
   await press('4')
   await page.getByText('Caught up for now').waitFor()
   await tap('Decks')
   assert.equal(await page.getByText(/Two devices graded/).count(),0)
   assert.deepEqual((await events()).sort((a,b)=>a.time-b.time).map(e=>[e.type,e.card]),[[action,'1'],['rate','2']])
 })
}

test('Space after clicking header Undo reveals the restored question exactly once',async t=>{
 const {page,press,tap,question,events}=await review(t)
 await press('Space')
 await press('4')
 await question('火')
 await press('Space')
 await press('4')
 await page.getByText('Caught up for now').waitFor()
 await tap('Undo')
 await question('火')
 await press('Space')
 assert.equal(await page.locator('.answer .word').innerText(),'火')
 const rows=await events()
 assert.equal(rows.length,3)
 assert.deepEqual(rows.filter(e=>e.type==='undo').map(e=>e.target),[rows.find(e=>e.card==='2').id])
 assert.equal(await page.locator('.review-top .new').innerText(),'1')
})

test('a failed note download still invalidates an open answer graded elsewhere',async t=>{
 const {page,press,tap,sync,question,events,files,failedReads}=await review(t)
 await press('Space')
 await page.locator('.answer').waitFor()
 const remote={v:1,id:randomUUID(),type:'rate',card:'1',parent:null,rating:4,time:noon-60000,interval:3,due:noon+3*day}
 files.set('events/'+remote.id,Buffer.from(JSON.stringify(remote)))
 const note='notes/'+'b'.repeat(64)
 files.set(note,Buffer.from('{}'))
 await sync()
 assert.deepEqual(failedReads,[note])
 await page.locator('.overview').waitFor()
 await page.getByText('That card changed on another device.').waitFor()
 await page.getByText(/Sync incomplete/).waitFor()
 await press('4')
 assert.deepEqual(await events(),[remote])
 await tap('Study now')
 await question('火')
})

test('undoing the winning grade promotes its competitor without reopening the card',async t=>{
 const {page,tap,press,sync,files,events}=await review(t,1)
 await press('Space')
 await press('4')
 await page.getByText('Caught up for now').waitFor()
 const [local]=await events()
 const rival={...local,id:randomUUID(),time:local.time+1,due:noon+12*day,interval:12,dueDay:'2027-01-27'}
 files.set('events/'+rival.id,Buffer.from(JSON.stringify(rival)))
 await sync()
 assert.equal((await events()).length,2)
 await tap('Undo')
 await page.locator('#undo').waitFor({state:'hidden'})
 await page.getByText('Caught up for now').waitFor()
 await press('Space')
 await press('4')
 const rows=await events()
 assert.equal(rows.length,3)
 assert.deepEqual(rows.filter(e=>e.type==='undo').map(e=>e.target),[local.id])
 await tap('Browse')
 assert.equal(await page.locator('.item small').innerText(),new Date(rival.due).toLocaleDateString('en-US',{timeZone:'UTC'}))
})

test('Settings returns to the exact answer unless another device graded it',async t=>{
 const {page,tap,press,events,files,sync}=await review(t)
 await press('Space')
 await tap('Settings')
 await page.getByLabel('Use original imported front').check()
 await page.getByLabel('Show example sentence').waitFor()
 await page.waitForFunction(()=>document.querySelector('[data-preference=example]').disabled)
 await press('Escape')
 assert.equal(await page.locator('.answer .word').innerText(),'月')
 assert.equal(await page.locator('.grade').count(),4)
 await tap('Settings')
 const remote={v:1,id:randomUUID(),type:'rate',card:'1',parent:null,rating:4,time:noon-60000,interval:3,due:noon+3*day}
 files.set('events/'+remote.id,Buffer.from(JSON.stringify(remote)))
 await sync()
 await tap('Back')
 await page.getByText('That card changed on another device.').waitFor()
 await press('4')
 assert.deepEqual((await events()).filter(e=>e.type==='rate'),[remote])
 await tap('Study now')
 await page.locator('.question .word').waitFor()
 assert.equal(await page.locator('.question .word').innerText(),'火')
})

test('Browse keeps search, expanded results and scroll after inspecting and suspending a card',async t=>{
 const {page,tap,press}=await review(t,125)
 await tap('Back')
 await tap('Browse')
 const search=page.getByRole('searchbox')
 await search.fill('ｶｰﾄﾞ')
 await tap('Show more')
 const row=page.locator('.item').filter({hasText:'カード102'})
 await row.scrollIntoViewIfNeeded()
 const top=await page.locator('main').evaluate(m=>m.scrollTop)
 assert.ok(top>0)
 await row.click()
 await tap('Settings')
 await tap('Back')
 await tap('Back to browse')
 assert.equal(await search.inputValue(),'ｶｰﾄﾞ')
 assert.equal(await page.locator('.item').count(),123)
 assert.equal(await page.locator('main').evaluate(m=>m.scrollTop),top)
 await row.click()
 await tap('Suspend')
 await row.locator('small').getByText('Suspended').waitFor()
 await tap('Suspended')
 assert.equal(await page.locator('.item').count(),1)
 await row.click()
 await tap('Unsuspend')
 await page.getByText('0 matches').waitFor()
 await tap('Suspended')
 await page.getByText('123 matches').waitFor()
 await press('Escape')
 await page.locator('.overview').waitFor()
})

test('a slow successful upload never pushes the next word around or hides a later save error',async t=>{
 let release
 const gate=new Promise(resolve=>{release=resolve})
 const {page,question,press,events,files}=await review(t,2,{put:()=>gate})
 const wordBox=()=>page.locator('.question .word').boundingBox()
 const first=await wordBox()
 await press('Space')
 await press('4')
 await question('火')
 assert.equal((await wordBox()).y,first.y)
 assert.equal(await page.locator('#notice').isVisible(),false)
 await page.evaluate(()=>{
   const add=IDBObjectStore.prototype.add
   IDBObjectStore.prototype.add=function(...args){
     const req=add.apply(this,args)
     if(this.name==='outbox')this.transaction.abort()
     return req
   }
 })
 await press('Space')
 await press('4')
 const failure=page.getByText(/Could not save/)
 await failure.waitFor()
 release(true)
 await page.waitForFunction(()=>new Promise(resolve=>{
   const req=window.testDB.transaction('outbox').objectStore('outbox').count()
   req.onsuccess=()=>resolve(!req.result)
 }))
 assert.equal((await events()).length,1)
 assert.equal([...files.keys()].filter(k=>k.startsWith('events/')).length,1)
 assert.ok(await failure.isVisible())
 assert.equal(await page.locator('.answer .word').innerText(),'火')
})

test('offline counter and last completed sync survive restart and clear only after confirmation',async t=>{
 let reject=true
 const {page,press,question,tap,sync,files}=await review(t,2,{put:()=>!reject})
 await press('Space');await press('4')
 await question('火')
 await page.getByText('Saved offline · 1 pending · Tap Sync to retry').waitFor()
 await press('Space');await press('4')
 await page.getByText(/2 pending/).waitFor()
 await page.reload()
 await page.waitForFunction(()=>!document.getElementById('sync').disabled)
 await page.getByText(/2 pending/).waitFor()
 assert.match(await page.locator('.last-sync').innerText(),/12:00/)
 assert.equal(await page.locator('.studied strong').innerText(),'2')
 assert.equal(await page.getByText('Study now',{exact:true}).count(),0)
 reject=false
 await page.evaluate(()=>{const now=Date.now()+120000;Date.now=()=>now})
 await sync()
 assert.equal(await page.locator('#notice').isVisible(),false)
 assert.match(await page.locator('.last-sync').innerText(),/12:02/)
 assert.equal([...files.keys()].filter(k=>k.startsWith('events/')).length,2)
 await tap('Browse')
 await page.getByText('2 matches').waitFor()
})

test('parent totals count each answer once and respect the parent limit',async t=>{
 const decks=[{id:'d',name:'Japanese::Kanji',options:{}},{id:'parent',name:'Japanese',options:{newLimit:1}}]
 const {page,tap,press}=await review(t,2,{decks})
 await press('Space')
 await press('4')
 await page.getByText('Daily limit reached').waitFor()
 await tap('Decks')
 assert.equal(await page.locator('.studied strong').innerText(),'1')
 assert.equal(await page.getByText('Study now',{exact:true}).count(),0)
 await tap('Undo')
 await page.getByText('1 ready to study').waitFor()
 assert.equal(await page.locator('.studied strong').innerText(),'0')
 for(const [width,height] of [[320,540],[844,390],[1024,768]]){
    await page.setViewportSize({width,height})
    assert.ok(await page.evaluate(()=>[document.documentElement,document.querySelector('main'),...document.querySelectorAll('.row')].every(e=>e.scrollWidth<=e.clientWidth+1)))
 }
})

test('reopening settings during a duplicate change keeps one in-flight choice',async t=>{
 let complete
 const pending=new Promise(resolve=>{complete=resolve})
 const {page,tap}=await review(t,1,{put:()=>pending})
 await tap('Settings')
 const duplicates=page.getByLabel('Allow duplicate cards')
 await duplicates.check()
 await tap('Back')
 await tap('Settings')
 assert.equal(await duplicates.isDisabled(),true)
 assert.equal(await duplicates.isChecked(),true)
 complete(true)
 await page.waitForFunction(()=>!document.querySelector('#duplicates').disabled)
 assert.equal(await duplicates.isChecked(),true)
 await tap('Back')
 assert.equal(await page.locator('#feedback').isVisible(),false)
})

test('Back waits for a slow preference save before restoring the prompt',async t=>{
 const {page,tap}=await review(t)
 await tap('Settings')
 await page.evaluate(()=>{
   const store=window.testDB.transaction('outbox','readwrite').objectStore('outbox')
   let hold=true
   const next=()=>{if(hold)store.count().onsuccess=next}
   window.releaseSettings=()=>{hold=false}
   next()
 })
 await page.getByLabel('Show furigana').uncheck()
 await tap('Back')
 assert.ok(await page.getByLabel('Show furigana').isVisible())
 await page.evaluate(()=>window.releaseSettings())
 await page.locator('.question').waitFor()
 await tap('Settings')
 assert.equal(await page.getByLabel('Show furigana').isChecked(),false)
})

test('a partial sync still caches media for the next offline session',async t=>{
 const {page,tap,files,sync}=await review(t)
 await tap('Back')
 await tap('Back')
 const image=Buffer.from('synthetic media')
 const root=gzipSync(JSON.stringify({v:1,decks:[{id:'d',name:'Japanese',options:{}}],
   cards:[{id:'1',word:'月',deckId:'d',position:1,due:0,state:0}],
   media:{pic:['image/png',[[hash(image),0,image.length]]]},offline:[hash(image)]}))
 files.set('notes/'+'a'.repeat(64),Buffer.from('{}'))
 files.set('manifest',Buffer.from(JSON.stringify({root:[hash(root)],cards:1,v:1,fsrs:7,media:1})))
 files.set('data/'+hash(root),root)
 files.set('data/'+hash(image),image)
 await sync()
 await page.getByText(/Sync incomplete/).waitFor()
 await page.getByText('Ready offline',{exact:true}).waitFor()
 assert.equal(await page.evaluate(key=>new Promise(resolve=>{
    const req=window.testDB.transaction('data').objectStore('data').getKey(key)
    req.onsuccess=()=>resolve(req.result)
 }),hash(image)),hash(image))
})

for(const action of ['Bury','Suspend']){
 test('a repeated '+action+' tap cannot change the next card',async t=>{
   const {page,tap,events,question}=await review(t)
   // One main-thread task per tap. Let the first local commit advance to the
   // next prompt before sending the second click at the same coordinates.
   await page.evaluate(async action=>{
     const control=()=>[...document.querySelectorAll('.review-top button')].find(b=>b.textContent===action)
     const click=detail=>control().dispatchEvent(new MouseEvent('click',{detail,clientX:350,clientY:75,bubbles:true}))
     click(1)
     const start=performance.now()
     while(!document.querySelector('.question')?.textContent.includes('火')){
       if(performance.now()-start>1000)throw Error('First tap did not advance')
       await new Promise(resolve=>setTimeout(resolve,5))
     }
     click(2)
   },action)
   assert.deepEqual((await events()).map(e=>e.card),['1'])
   await question('火')
   await page.waitForTimeout(260)
   await tap(action)
   await page.getByText('Caught up for now').waitFor()
   assert.deepEqual((await events()).map(e=>e.card).sort(),['1','2'])
 })
}

test('refresh preserves the reading position in Decks and a short landscape overview',async t=>{
 const decks=Array.from({length:40},(_,i)=>({id:i?String(i):'d',name:'Deck '+i,options:{}}))
 const {page,tap,sync}=await review(t,2,{decks})
 await tap('Back')
 await tap('Back')
 const main=page.locator('main')
 const verify=async()=>{
   const top=await main.evaluate(m=>m.scrollTop= Math.min(m.scrollHeight-m.clientHeight,600))
   assert.ok(top>0)
   await sync()
   assert.equal(await main.evaluate(m=>m.scrollTop),top)
 }
 await verify()
 await page.setViewportSize({width:700,height:300})
 await page.locator('.deck').first().click()
 await verify()
})

test('undo during inspection restores the local card without a remote-change alert',async t=>{
 const {page,tap}=await review(t)
 await tap('Back')
 await tap('Browse')
 const first=page.locator('.item').first()
 await first.click()
 await tap('Suspend')
 await first.locator('small').getByText('Suspended').waitFor()
 await first.click()
 await tap('Undo')
 await page.locator('#undo').waitFor({state:'hidden'})
 assert.doesNotMatch(await page.locator('body').innerText(),/another device/)
 await page.getByRole('button',{name:'Suspend',exact:true}).waitFor()
})


test('an in-flight media download leaves sync usable and cannot override a newer collection',async t=>{
 let release,started,reads=0
 const pending=new Promise(resolve=>{release=resolve})
 const reading=new Promise(resolve=>{started=resolve})
 const media=Buffer.from('slow offline media'),key='data/'+hash(media)
 const {page,files,tap,sync,events}=await review(t,1,{get:async name=>{
   if(name===key){reads++;started();await pending}
 }})
 const original=files.get('manifest')
 const root=gzipSync(JSON.stringify({v:1,decks:[{id:'d',name:'Japanese',options:{}}],
   cards:[{id:'1',word:'月',deckId:'d',position:1,due:0,state:0}],
   media:{pic:['image/png',[[hash(media),0,media.length]]]},offline:[hash(media)]}))
 files.set('manifest',Buffer.from(JSON.stringify({root:[hash(root)],cards:1,v:1,fsrs:7,media:1})))
 files.set('data/'+hash(root),root)
 try{
    await tap('Sync')
    await reading
    assert.equal(await page.locator('#sync').isEnabled(),true)
    const remote={v:1,id:randomUUID(),type:'rate',card:'1',parent:null,rating:4,time:noon-60000,interval:3,due:noon+3*day}
    files.set('events/'+remote.id,Buffer.from(JSON.stringify(remote)))
    await page.evaluate(()=>document.dispatchEvent(new Event('visibilitychange')))
    await page.getByText('That card changed on another device.').waitFor()
    assert.deepEqual(await events(),[remote])
    assert.equal(reads,1)
    await tap('Back')
    files.set('manifest',original)
    await sync()
    await page.getByText('Ready offline',{exact:true}).waitFor()
 }finally{release()}
 // The old request returns missing data. Only the current pack may set status.
 await page.waitForTimeout(150)
 assert.equal(await page.locator('#offline').innerText(),'Ready offline')
})
