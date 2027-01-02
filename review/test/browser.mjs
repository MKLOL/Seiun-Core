import {build} from 'esbuild'
import {chromium} from 'playwright-core'
import {readFileSync as read} from 'node:fs'
import {createHash} from 'node:crypto'
import {gzipSync} from 'node:zlib'
import assert from 'node:assert/strict'

const path=process.argv[2]
const browser=await chromium.launch({channel:'chrome',headless:true,args:['--mute-audio','--disable-background-networking']})
try{
const page=await browser.newPage({viewport:{width:390,height:844},locale:'en-US'})
const errors=[]
page.on('pageerror',e=>{errors.push(e.name);console.log('error',e.name)})
await page.addInitScript(()=>{window.Audio=class{play(){throw new Error('disabled for test')}pause(){}removeAttribute(){} }})
const doc={v:1,decks:[{id:'1',name:'Japanese',options:{newLimit:15,reviewLimit:100}}],cards:[{
 id:'1',deckId:'1',word:'近い',reading:'近[ちか]い',sentence:' 駅[えき]が <b>近[ちか]い</b>。',meaning:'Near',back:'<div class="ig-word"><ruby>近<rt>ちか</rt></ruby>い</div><p>Near</p><img src="https://forbidden.invalid" onerror="window.bad=1"><script>window.bad=1</script>',position:1,due:0,state:0}],media:{},offline:[]}
const files=new Map()
const hash=data=>createHash('sha256').update(data).digest('hex')
const root=gzipSync(JSON.stringify(doc))
files.set('data/'+hash(root),root)
files.set('manifest',Buffer.from(JSON.stringify({root:[hash(root)],cards:1,v:1,fsrs:7,media:0})))
let blocked=0,online=true,chunkRequests=0
await page.route('**/*',async route=>{
 const req=route.request(),url=req.url()
 if(url==='https://study.local/')return route.fulfill({contentType:'text/html',body:read('dist/study.html')})
 if(url!=='https://study.local/rpc'){blocked++;return route.abort()}
 const {op,key,value,account}=req.postDataJSON()
 if(op!=='identity'){
   assert.equal(account,'anon')
   if(!online)return route.fulfill({status:503,body:''})
   if(key.includes('/data/'))chunkRequests++
 }
 const name=key.replace(/^study\/v1\//,'')
 let result
 if(op==='identity')result='anon'
 if(op==='get')result=(path&&name!=='duplicates'?read(path+'/'+name):files.get(name))?.toString('base64')??null
 if(op==='list')result=[...files].filter(([k])=>k.startsWith(name)).map(([k,b])=>({key:'study/v1/'+k,etag:'sha256:'+hash(b)}))
 if(op==='put'){files.set(name,Buffer.from(value));result=true}
 return route.fulfill({contentType:'application/json',body:JSON.stringify(result)})
})
page.setDefaultTimeout(12000)
await page.goto('https://study.local/')
await page.locator('.deck').first().waitFor()
const tap=name=>page.getByRole('button',{name,exact:true}).click()
if(path){
 await page.getByText('Ready offline',{exact:true}).waitFor({timeout:90000})
 const count=await page.locator('.deck').count()
 assert.ok(count>0&&chunkRequests>0)
 const before=chunkRequests
 await tap('Sync')
 await page.waitForFunction(()=>!document.querySelector('#sync').disabled)
 assert.equal(chunkRequests,before)
 online=false
 await page.reload()
 await page.getByText('Ready offline',{exact:true}).waitFor()
 await page.getByText('Offline · Reviews are saved on this device').waitFor()
 for(let i=0;i<count;i++){
   if((await page.locator('.deck small').nth(i).textContent()).startsWith('0 '))continue
   await page.locator('.deck').nth(i).click()
   await tap('Browse')
   await page.locator('.item').first().click()
   await page.locator('.answer').waitFor()
   assert.ok(await page.locator('.answer').evaluate(e=>e.innerText.trim().length>0))
   if(await page.locator('img').count())await page.waitForFunction(()=>document.images[0]?.naturalWidth>0)
   assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth),false)
   await tap('Back to browse');await tap('Back');await tap('Back')
 }
 console.log('Imported deck passed offline cold reload.',count,'decks,',before,'chunks, no downloads on repeat. No network and no grades.')
}else{
 assert.equal(await page.locator('.deck small').innerText(),'1 card')
 await tap('Study now')
 await page.locator('.word').waitFor()
 assert.equal(await page.locator('rt').innerText(),'ちか')
 assert.equal(await page.locator('.example').count(),0)
 for(const key of ['1','2','3','4'])await page.keyboard.press(key)
 assert.equal(await page.locator('.question').count(),1)
 assert.equal(await page.locator('.grade').count(),0)
 assert.equal(await page.locator('.new[aria-current=true]').innerText(),'1')
 assert.ok(await page.locator('.new[aria-current=true]').evaluate(e=>getComputedStyle(e).textDecorationLine.includes('underline')))
 await tap('Settings')
 await page.getByText('Show furigana').click()
 await page.waitForTimeout(120)
 await page.getByText('Show example sentence').click()
 await page.waitForTimeout(120)
 await page.getByText('Allow duplicate cards').click()
 await page.getByText('Saved to Book Sync').waitFor()
 assert.equal(files.get('duplicates').toString(),'true')
 await tap('Back')
 await page.locator('.question .word').waitFor()
 assert.equal(await page.locator('rt').count(),0)
 assert.equal(await page.locator('.example').innerText(),'駅が近い。')
 await tap('Show answer')
 assert.equal(await page.locator('.grade').count(),4)
 assert.equal(await page.locator('.answer rt').innerText(),'ちか')
 assert.equal(await page.evaluate(()=>window.bad),undefined)
 assert.equal(blocked,0)
 const gradedAfter=await page.evaluate(()=>{const t=Date.now()+660000;Date.now=()=>t;return t})
 await page.locator('.g3').click()
 await page.getByText('Caught up for now').waitFor()
 const ratings=()=>[...files.entries()].filter(([k,v])=>k.startsWith('events/')&&JSON.parse(v).type==='rate')
 // The page does not flash a notice on successful uploads. Wait for the
 // actual server receipt instead of racing the asynchronous write.
 async function waitForRatings(count){
   for(let i=0;i<200&&ratings().length<count;i++)await page.waitForTimeout(20)
   assert.equal(ratings().length,count)
 }
 await waitForRatings(1)
 const rates=[...files.entries()].filter(([k])=>k.startsWith('events/')).map(([,v])=>JSON.parse(v)).filter(e=>e.type==='rate')
 assert.equal(rates.length,1)
 assert.equal(rates[0].time,gradedAfter)
 await tap('Undo')
 await page.locator('.question').waitFor()
 online=false
 await page.keyboard.press('Space')
 await page.keyboard.press('4')
 await page.getByText('Caught up for now').waitFor()
 await page.reload()
 await page.locator('.deck').first().waitFor()
 assert.equal(await page.locator('.deck .counts').innerText().then(s=>s.replace(/\s/g,'')),'000')
 assert.equal(ratings().length,1)
 online=true
 for(let i=0;i<2;i++){
   await tap('Sync')
   await page.waitForFunction(()=>!document.querySelector('#sync').disabled)
   assert.equal(ratings().length,2)
 }
 assert.equal(await page.locator('#more').count(),0)
 // Sync in Settings must show remote changes without invalidating a tap.
 await tap('Settings')
 files.set('duplicates',Buffer.from('false'))
 const changed={v:1,id:crypto.randomUUID(),time:Date.now()+3600000,type:'settings',changes:{furigana:true,original:true}}
 files.set('events/'+changed.id,Buffer.from(JSON.stringify(changed)))
 await tap('Sync')
 await page.waitForFunction(()=>!document.querySelector('#sync').disabled)
 assert.equal(await page.getByLabel('Allow duplicate cards').isChecked(),false)
 assert.equal(await page.getByLabel('Show furigana').isChecked(),true)
 assert.equal(await page.getByLabel('Show example sentence').isDisabled(),true)
 await tap('Back')
 // Use a two-card daily-limit deck. Yesterday's counters must expire before
 // any network reply, even with the same tab still open and no connectivity.
 const dayDoc={...doc,decks:[{...doc.decks[0],options:{newLimit:1,rollover:2}}],
   cards:['2','3'].map(id=>({...doc.cards[0],id}))}
 const daily=gzipSync(JSON.stringify(dayDoc))
 files.set('data/'+hash(daily),daily)
 files.set('manifest',Buffer.from(JSON.stringify({root:[hash(daily)],cards:2,v:1,fsrs:7,media:0})))
 await tap('Sync')
 await page.waitForFunction(()=>!document.querySelector('#sync').disabled)
 await tap('Study now');await tap('Show answer')
 await page.getByRole('button',{name:'Back',exact:true}).focus()
 await page.keyboard.press('Enter')
 await page.getByText('To review',{exact:true}).waitFor()
 assert.equal(ratings().length,2)
 await tap('Study now');await tap('Show answer')
 await page.locator('.g0').focus()
 await page.keyboard.press('Enter')
 await page.locator('.question').waitFor()
 await waitForRatings(3)
 assert.equal(JSON.parse(ratings().at(-1)[1]).rating,1)
 await tap('Show answer');await page.keyboard.press('4')
 await page.getByText('Daily limit reached').waitFor()
 await waitForRatings(4)
 online=false
 await page.evaluate(()=>{const next=Date.now()+86400000;Date.now=()=>next;window.dispatchEvent(new Event('focus'))})
 await page.getByRole('button',{name:'Study now',exact:true}).waitFor()
 await page.getByText('Offline · Reviews are saved on this device').waitFor()
 await tap('Back');await tap('Browse')
 online=true
 const search=page.getByRole('searchbox')
 await search.fill('近い')
 await search.evaluate(el=>{el.setSelectionRange(0,1);window.dispatchEvent(new Event('online'))})
 await page.waitForFunction(()=>!document.querySelector('#sync').disabled)
 assert.deepEqual(await search.evaluate(el=>[document.activeElement===el,el.selectionStart,el.selectionEnd]),[true,0,1])
 files.set('manifest',Buffer.from(JSON.stringify({root:[hash(root)],cards:1,v:1,fsrs:7,media:0})))
 console.log('Settings refresh, focused keyboard grades, and offline day rollover passed.')
 // Use a native bridge with a fresh, synthetic deck. Opening/dismissing a
 // report must never grade a card or include the menu in the screenshot.
 await page.setViewportSize({width:320,height:640})
 await page.addInitScript(fixture=>{
   window.reports=[]
   window.SeiunCards={postMessage(text){
      const {op,id,key}=JSON.parse(text)
      const result=op==='identity'?'android-fixture':op==='get'?fixture[key.slice(9)]??null:op==='list'?[]:true
      if(op==='report')window.reports.push({open:document.querySelector('dialog').open,buttons:document.querySelectorAll('.grade').length})
      window.SeiunCards.onmessage({data:JSON.stringify({id,result})})
   }}
 },Object.fromEntries([...files].filter(([k])=>k==='manifest'||k.startsWith('data/')).map(([k,b])=>[k,b.toString('base64')])))
 await page.reload()
 await tap('Study now')
 await tap('Show answer')
 await tap('More options')
 await page.keyboard.press('1')
 await page.keyboard.press('Escape')
 await page.waitForFunction(()=>!document.querySelector('dialog').open)
 assert.deepEqual(await page.evaluate(()=>window.reports),[])
 assert.equal(await page.locator('#settings').isVisible(),false)
 await tap('More options')
 await tap('Settings')
 await page.locator('#duplicates').waitFor()
 assert.equal(await page.locator('dialog').isVisible(),false)
 await tap('More options')
 assert.equal(await page.locator('#settings').isVisible(),false)
 assert.equal(await page.locator('#report').isVisible(),true)
 await page.keyboard.press('Escape')
 await tap('Back')
 await page.locator('.answer').waitFor()
 assert.equal(await page.locator('.grade').count(),4)
 assert.deepEqual(await page.evaluate(()=>window.reports),[])
 for(const [width,height] of [[320,640],[920,375],[1024,1366]]){
    await page.setViewportSize({width,height})
    assert.ok(await page.evaluate(()=>{
       const rect=q=>document.querySelector(q).getBoundingClientRect()
       return rect('main').height>innerHeight*.4&&rect('.answer').top<rect('#buttons').top
         &&rect('#buttons').bottom<=innerHeight+1&&rect('#buttons').bottom>=innerHeight-1
         &&rect('#more').width>=44&&rect('#more').right<=innerWidth
    }))
    await tap('More options')
    for(const id of ['#settings','#report']){
       assert.ok(await page.locator(id).evaluate(b=>{
          const {left,right,top,bottom,height}=b.getBoundingClientRect()
          return left>=0&&right<=innerWidth&&top>0&&bottom<=innerHeight&&height>=48&&document.elementFromPoint((left+right)/2,(top+bottom)/2)===b
       }))
    }
    await page.keyboard.press('Escape')
 }
 assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth),false)
 for(let i=1;i<=2;i++){
    await tap('More options')
    await tap('Report a bug')
    await page.waitForFunction(n=>window.reports.length===n,i)
    assert.deepEqual(await page.evaluate(()=>window.reports.at(-1)),{open:false,buttons:4})
    assert.equal(await page.locator('.answer rt').innerText(),'ちか')
 }
 // Use a second, offline-capable account and a fixed midday clock so interval
 // labels never depend on when the test crosses the study day boundary.
 const practice={...doc,decks:[{id:'1',name:'Default',options:{}},{...doc.decks[0],id:'2'}],
    cards:['月','火','水'].map((word,i)=>({id:String(i+10),deckId:'2',word,state:0,due:0,position:i}))}
 const data=gzipSync(JSON.stringify(practice))
 files.set('data/'+hash(data),data)
 files.set('manifest',Buffer.from(JSON.stringify({root:[hash(data)],cards:3,v:1,fsrs:7,media:0})))
 const studyPage=await browser.newPage({viewport:{width:320,height:540}})
 studyPage.on('pageerror',e=>errors.push(e.name))
 studyPage.setDefaultTimeout(5000)
 await studyPage.route('**/*',async route=>route.request().url()==='https://study.local/'
    ?route.fulfill({contentType:'text/html',body:read('dist/study.html')}):route.abort())
 await studyPage.addInitScript(fixture=>{
   let time=new Date(2027,0,1,12).valueOf()
   Date.now=()=>++time
   window.SeiunCards={postMessage(text){
      const {op,id,key}=JSON.parse(text)
      const result=op==='identity'?'shortcuts':op==='get'?fixture[key.slice(9)]??null:op==='list'?[]:true
      window.SeiunCards.onmessage({data:JSON.stringify({id,result})})
   }}
 },Object.fromEntries([...files].filter(([k])=>k==='manifest'||k.startsWith('data/')).map(([k,b])=>[k,b.toString('base64')])))
 await studyPage.goto('https://study.local/')
 const press=key=>studyPage.keyboard.press(key)
 const word=async text=>studyPage.getByText(text,{exact:true}).waitFor()
 const deck=studyPage.locator('.deck')
 await deck.click()
 const order=studyPage.getByRole('combobox',{name:'New cards'})
 await order.selectOption({index:2})
 await studyPage.waitForFunction(()=>!document.querySelector('select').disabled)
 assert.equal(await studyPage.evaluate(()=>document.querySelector('.overview').scrollWidth<=document.querySelector('.overview').clientWidth),true)
 await studyPage.getByText('Study now',{exact:true}).click()
 await word('月')
 await press('Space')
 await studyPage.locator('.grade').first().waitFor()
 assert.deepEqual((await studyPage.locator('.grade small').allTextContents()).slice(0,3),['<1m','<6m','<10m'])
 await press('4');await word('火')
 await press('-');await word('水')
 await press('@');await word('Caught up for now')
 await press('u');await word('水')
 await press('Control+z');await word('火')
 await press('Meta+z');await word('月')
 await press('-');await word('火')
 await press('-');await word('水')
 await studyPage.getByRole('button',{name:'Back',exact:true}).click()
 await studyPage.getByText('Unbury (2)',{exact:true}).click()
 await studyPage.waitForFunction(()=>document.querySelector('.overview .new')?.textContent==='3')
 await studyPage.reload()
 await deck.click()
 assert.equal(await order.evaluate(s=>s.selectedIndex),2)
 assert.equal(await studyPage.locator('.overview .new').innerText(),'3')
 await studyPage.close()
 console.log('Shortcut, interval, multi-level undo, deck order and bulk unbury checks passed.')
 console.log('Android reports preserve the answer and dismiss the menu before capture.')
 console.log('Browser passed. Ruby, toggles, grades, Undo, keyboard, persistence, injection protection.')
}
// Use only synthetic fields here. This also exercises the renderer directly
// so a prompt regression cannot pass by comparing two copies of the answer.
const renderer=await build({entryPoints:['src/cards.js'],globalName:'ui',write:false,bundle:true})
const preview=await browser.newPage()
await preview.route('**/*',r=>r.abort())
await preview.addScriptTag({content:renderer.outputFiles[0].text})
const result=await preview.evaluate(async()=>{
 const view=ui.cardView({media(){throw Error('Unexpected media')}})
 const card={word:'月',reading:'月[つき]',sentence:'月が出た',back:'<div class="ig-word">月</div>'}
 const node=async (c,answer=false,original=false)=>{
   const target=document.createElement('section')
   await view.render(c,{original,furigana:true,example:true,autoplay:false},answer,target)
   return target
 }
 const hidden=await node({word:'{{c1::moon}}',front:'The <span class="cloze">[...]</span> is out.',back:'The moon is out.'})
 if(hidden.textContent!=='The [...] is out.')throw Error('Cloze prompt exposed a hidden word')
 const prompts=[]
 for(const original of [false,true]){
   for(const [kind,front] of [
     ['kanji','<div class="front"><span class="medium"><a>moon</a></span></div>'],
     ['word','<main class="ig-prompt" lang="en">The moon is out.</main>']
   ]){
     const target=await node({...card,kind,front},false,original)
     prompts.push(target.textContent)
   }
 }
 const mined=await node({...card,front:'<div class="def-header">duplicate header</div><div class="ig-front-word">月</div>'},false,true)
 const gloss='<div class="yomitan-glossary"><ul class="gloss-sc-ul"><li>moon</li><li>month</li></ul></div>'
 const back='<div class="ig-word-translation">'+gloss+'</div><div class="ig-translation">Moon.WordReadingRomajiMeaning月Grammar: notes</div><details class="ig-details"><div class="ig-primary">'+gloss+'</div></details>'
 const answer=await node({...card,back},true)
 const single=await node({...card,back:'<div class="ig-word-translation">'+gloss+'</div>'},true)
 return {prompts,original:mined.textContent,gloss:answer.querySelector('.ig-word-translation').textContent,
   details:answer.querySelectorAll('.ig-details .gloss-sc-ul li').length,
   unmatched:single.querySelectorAll('.gloss-sc-ul li').length,
   translation:answer.querySelector('.ig-translation').textContent,
   notes:answer.querySelector('.breakdown').textContent.includes('Grammar: notes')}
})
assert.deepEqual(result,{prompts:['moon','The moon is out.','moon','The moon is out.'],original:'月',
   gloss:'moon; month',details:2,unmatched:2,translation:'Moon.',notes:true})
console.log('Recall direction, vocabulary, original fronts and complete dictionary details passed.')
const played=await preview.evaluate(async()=>{
 const calls=[],resolvers={}
 window.Audio=class {constructor(src){this.src=src}play(){calls.push(this.src)}pause(){}removeAttribute(){}}
 const view=ui.cardView({media:(_,file)=>new Promise(ok=>{resolvers[file]=()=>ok(new Blob(['test']))})})
 const target=document.createElement('section')
 const render=()=>view.render({word:'月',back:'[sound:a.mp3] [sound:b.mp3]'},{autoplay:true},true,target)
 const tick=()=>new Promise(resolve=>setTimeout(resolve,0))
 await render()
 target.querySelectorAll('.sound')[1].click()
 resolvers['b.mp3']();await tick()
 const afterTap=calls.length
 resolvers['a.mp3']();await tick()
 const afterSlowAutoplay=calls.length
 target.replaceChildren()
 await render()
 view.pause()
 resolvers['a.mp3']();await tick()
 view.stop()
 return [afterTap,afterSlowAutoplay,calls.length]
})
assert.deepEqual(played,[1,1,1])
console.log('Delayed autoplay cannot override the latest tap or resume from background.')
assert.deepEqual(errors,[])
}finally{await browser.close()}
