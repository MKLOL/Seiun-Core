import {test} from 'node:test'
import assert from 'node:assert/strict'
import {readFileSync} from 'node:fs'
import {chromium} from 'playwright-core'

test('private preview uses the answer and prompt renderers with no RPC, network or storage',async t=>{
 const browser=await chromium.launch({channel:'chrome',headless:true,args:['--mute-audio','--disable-background-networking']})
 t.after(()=>browser.close())
 for(const tag of [false,true]){
  const page=await browser.newPage()
  const errors=[]
  page.on('pageerror',e=>errors.push(e.message))
  let html=readFileSync(new URL('../dist/study.html',import.meta.url),'utf8')
  if(tag)html=html.replace('<head>','<head><meta name="seiun-mode" content="preview">')
  await page.addInitScript(()=>{
    window.calls=0
    window.SeiunCards={postMessage:()=>calls++}
    window.Audio=class{constructor(){window.calls++}}
  })
  await page.route('**/*',r=>r.request().isNavigationRequest()?r.fulfill({contentType:'text/html',body:html}):(errors.push('network'),r.abort()))
  await page.goto('https://example.test/'+(tag?'':'#preview'))
  const note={v:1,id:'a'.repeat(64),created:87,word:'閉める',reading:'しめる',fields:{MainDefinition:'to lock',Sentence:'鍵なんて閉めない'},media:[]}
  const render=(value,answer)=>page.evaluate(([n,a])=>window.previewStudyCard(n,a),[value,answer])
  await render(note,true)
  assert.match(await page.locator('.answer').textContent(),/to lock/)
  assert.equal(await page.locator('rt').first().textContent(),'し')
  await render(JSON.stringify({...note,word:'飼う',reading:'かう'}),false)
  assert.equal(await page.locator('.question .word').textContent(),'飼かう')
  assert.doesNotMatch(await page.locator('body').textContent(),/閉める|to lock/)
  await page.evaluate(()=>window.dispatchEvent(new Event('online')))
  assert.equal(await page.evaluate(()=>window.calls),0)
  assert.equal(await page.evaluate(async()=>(await indexedDB.databases()).length),0)
  assert.deepEqual(errors,[])
  await page.close()
 }
})
