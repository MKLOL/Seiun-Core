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

async function review(t,count=2){
 const page=await browser.newPage({viewport:{width:390,height:844},locale:'en-US',timezoneId:'UTC',serviceWorkers:'block'})
 const errors=[],failedReads=[]
 page.setDefaultTimeout(5000)
 page.on('pageerror',e=>errors.push(e.message))
 t.after(async()=>{
   await page.close()
   assert.deepEqual(errors,[])
 })
 const cards=['月','火'].slice(0,count).map((word,i)=>({id:String(i+1),word,deckId:'d',position:i,due:0,state:0}))
 const root=gzipSync(JSON.stringify({v:1,cards,decks:[{id:'d',name:'Japanese',options:{}}],media:{},offline:[]}))
 const files=new Map([['data/'+hash(root),root],['manifest',Buffer.from(JSON.stringify({root:[hash(root)],cards:count,v:1,fsrs:7,media:0}))]])
 await page.route('**/*',async route=>{
   const req=route.request()
   if(req.url()==='https://study.local/')return route.fulfill({contentType:'text/html',body:html})
   if(req.url()!=='https://study.local/rpc'){errors.push('Unexpected request');return route.abort()}
   const {op,key,value}=req.postDataJSON(),name=key.replace(/^study\/v1\//,'')
   let result
   if(op==='identity')result='interactions'
   if(op==='get'){
     if(name.startsWith('notes/')){
       failedReads.push(name)
       return route.fulfill({status:503,body:''})
     }
     result=files.get(name)?.toString('base64')??null
   }
   if(op==='list')result=[...files].filter(([k])=>k.startsWith(name)).map(([k,b])=>({key:'study/v1/'+k,etag:'sha256:'+hash(b)}))
   if(op==='put'){files.set(name,Buffer.from(value));result=true}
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
