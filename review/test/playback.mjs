// Run with node test/playback.mjs. Never create a real audio or speech player.
import assert from 'node:assert/strict'
import {build} from 'esbuild'
import {chromium} from 'playwright-core'

const bundle=await build({entryPoints:['src/cards.js'],bundle:true,globalName:'ui',write:false})
const browser=await chromium.launch({channel:'chrome',headless:true,args:['--mute-audio','--disable-background-networking']})
try {
 const page=await browser.newPage()
 const errors=[]
 page.on('pageerror',error=>errors.push(error.message))
 await page.route('**/*',route=>route.abort())
 await page.addScriptTag({content:bundle.outputFiles[0].text})
 const results=await page.evaluate(async()=>{
   const results={},played=[],waiting=new Map()
   const tick=()=>new Promise(resolve=>setTimeout(resolve,0))
   const take=()=>played.splice(0)
   let current
   window.Audio=class{
      constructor(url){this.url=url}
      play(){current=this;played.push(this.url)}
      pause(){}
      removeAttribute(){}
   }
   window.SpeechSynthesisUtterance=class{constructor(text){this.text=text}}
   Object.defineProperty(window,'speechSynthesis',{value:{
     speak(token){current=token;played.push(token.lang+' '+token.text)},
     cancel(){}
   }})
   URL.createObjectURL=name=>name
   URL.revokeObjectURL=()=>{}
   const view=ui.cardView({async media(_,name){
     if(name==='missing')throw Error('missing')
     if(name==='late')await new Promise(resolve=>waiting.set(name,resolve))
     return name
   }})
   const end=async(item=current)=>{(item.onended||item.onend)();await tick()}
   const target=document.createElement('section')
   const card={word:'月',front:'月 [sound:q]',back:'[sound:word][tts:ja_JP:つき]<audio><source src="clip"></audio>'}
   const show=async({data=card,answer=true,original=true,autoplay=true,skipQuestionOnReplay=false}={})=>{
     target.replaceChildren()
     await view.render(data,{original,autoplay,skipQuestionOnReplay,furigana:true},answer,target)
     await tick()
   }
   await show({answer:false,original:false})
   view.replay()
   await tick()
   results.simple=take()
   await show({answer:false})
   results.question=take()
   await show()
   results.first=take()
   await end();await end();await end()
   results.after=take()
   view.replay();await tick();await end();await end();await end()
   results.replay=take()
   await show({autoplay:false,skipQuestionOnReplay:true})
   results.disabled=take()
   view.replay();await tick()
   const interrupted=current
   target.querySelectorAll('.sound')[2].click()
   await tick();await end(interrupted);await end()
   results.manual=take()
   await show({data:{word:'海',back:'[sound:missing][sound:voice][sound:sentence]'}})
   const broken=current
   broken.onerror();await end(broken)
   results.unavailable=take()
   await show({data:{word:'海',back:'[sound:late][sound:voice]'}})
   target.querySelectorAll('.sound')[1].click()
   await tick();waiting.get('late')();await tick()
   results.slow=take()
   await show({data:{word:'海',back:'[sound:late][sound:voice]'}})
   view.pause();waiting.get('late')();await tick()
   results.hidden=take()
   await show()
   const old=current
   await show({answer:false})
   await end(old)
   results.old=take()
   await show({data:{word:'海',wordAudio:'[sound:word]',sentenceAudio:'[sound:clip]',media:[
      {name:'clip',mime:'audio/mp4'},{name:'word',mime:'audio/mp4'}
   ]}})
   await end();await end()
   results.mined=take()
   results.labels=target.querySelector('.ig-audio').textContent
   view.stop()
   view.replay()
   await tick()
   results.stopped=take()
   return results
 })
 assert.deepEqual(results,{
    simple:[],question:['q'],first:['word'],after:['ja-JP つき','clip'],
    replay:['q','word','ja-JP つき','clip'],disabled:[],manual:['word','clip'],
    unavailable:['voice','sentence'],slow:['voice'],hidden:[],old:['word','q'],
    mined:['word','clip'],labels:'Word ▶Sentence ▶',stopped:[]
 })
 assert.deepEqual(errors,[])
 console.log('Passed muted question, answer, manual, replay, TTS, failure recovery and stale playback checks.')
} finally { await browser.close() }
