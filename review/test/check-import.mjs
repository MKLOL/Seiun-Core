// Optional read-only check against a local pack. Never print study material.
import {createHash} from 'node:crypto'
import {readFileSync} from 'node:fs'
import {gunzipSync} from 'node:zlib'
import {build} from 'esbuild'
import {chromium} from 'playwright-core'
import assert from 'node:assert/strict'

const path=process.argv[2]
if(!path)throw Error('Pass the path to a private study pack')
const manifest=JSON.parse(readFileSync(path+'/manifest'))
const collection=JSON.parse(gunzipSync(Buffer.concat(manifest.root.map(hash=>{
  if(!/^[a-f0-9]{64}$/.test(hash))throw Error('Invalid root')
  const part=readFileSync(path+'/data/'+hash)
  if(createHash('sha256').update(part).digest('hex')!==hash)throw Error('Corrupt data')
  return part
}))))
const js=await build({entryPoints:['src/cards.js'],globalName:'ui',write:false,bundle:true})
const browser=await chromium.launch({channel:'chrome',headless:true,args:['--mute-audio','--disable-background-networking']})
try{
 const page=await browser.newPage()
 await page.route('**/*',r=>r.abort())
 await page.addScriptTag({content:js.outputFiles[0].text})
 let checked=0,prompts=0,empty=0,mismatch=0,misses=0,examples=0
 for(let i=0;i<collection.cards.length;i+=100){
    const cards=collection.cards.slice(i,i+100)
    const result=await page.evaluate(async batch=>{
       const view=ui.cardView({media:async(c,k)=>{throw Error('media disabled')}})
       let prompts=0,empty=0,mismatch=0,misses=0,examples=0
       for(const card of batch){
         const shown=ui.front(card,{furigana:true})
         const plain=ui.front(card,{furigana:false,example:true})
         const original=document.createElement('template')
         original.innerHTML=card.front||''
         const cue=original.content.querySelector('.ig-prompt[lang="en"]')||
           (card.kind==='kanji'&&original.content.querySelector('.front .medium'))
         const expected=cue?.textContent?.trim()||card.word
         if(plain.querySelector('rt')||(plain.querySelector('.word')||plain).textContent!==expected)mismatch++
         if(plain.querySelector('.example'))examples++
         if(!cue&&card.reading&&card.word.match(/[一-龯々㐀-䶿]/)&&!shown.querySelector('rt'))misses++
         shown.querySelectorAll('rt,rp').forEach(n=>n.remove())
         if(shown.textContent.replace(/\s/g,'')!==expected.replace(/\s/g,''))mismatch++
         if(cue){
           prompts++
           const saved=document.createElement('div')
           await view.render(card,{original:true,example:true,furigana:true},false,saved)
           if(saved.textContent!==expected)mismatch++
         }
         const answer=document.createElement('div')
         await view.render(card,{furigana:true,autoplay:false},true,answer)
         if(!answer.textContent.trim())empty++
       }
       return {prompts,empty,mismatch,misses,examples}
    },cards)
    checked+=cards.length;prompts+=result.prompts
    empty+=result.empty;mismatch+=result.mismatch;misses+=result.misses;examples+=result.examples
 }
 console.log({checked,prompts,empty,mismatch,misses,examples})
 assert.equal(checked,manifest.cards)
 assert.equal(mismatch+empty,0)
}finally{await browser.close()}
