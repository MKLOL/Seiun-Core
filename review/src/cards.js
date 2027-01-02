import DOMPurify from 'dompurify'

export const el=(tag,cls='',text='')=>{
 const node=document.createElement(tag)
 if(cls)node.className=cls
 if(text)node.textContent=text
 return node
}
function clean(input,small=false){
 return DOMPurify.sanitize(String(input||''),{RETURN_DOM_FRAGMENT:true,
  ALLOWED_TAGS:small?['ruby','rt','rp','b','strong','em','br','span','i']:
  ['ruby','rt','rp','b','strong','i','span','em','br','hr','div','p','details','summary','ol','ul','li','small','sub','sup','img','table','thead','tbody','tr','th','td','blockquote','h1','h2','h3','h4','code','pre','del','u','mark','section','audio','source'],
  ALLOWED_ATTR:small?[]:['class','lang','src','alt','title','open','colspan','rowspan'],ALLOW_DATA_ATTR:false})
}
const plain=node=>{
 const copy=node.cloneNode(true)
 copy.querySelectorAll('rt,rp').forEach(n=>n.remove())
 return copy.textContent.trim()
}
const normalize=s=>s.replace(/\s+/g,'').normalize('NFC')
function ruby(base,kana){
 const elem=el('ruby','',base)
 elem.append(el('rt','',kana))
 return elem
}
// Anki's native field form is " 食[た]べる". Keep okurigana at the baseline.
export function wordNode(card,show){
 const term=el('div','word')
 term.lang='ja'
 const word=card.word
 const field=clean(card.reading,true)
 const reading=field.textContent.trim()
 if(!show||!reading||reading===word||!/[一-龯々㐀-䶿]/.test(word))term.textContent=word
 else if(field.querySelector('ruby')&&normalize(plain(field))===normalize(word))term.append(field)
 else if(card.kind==='kanji'&&reading.includes('、')){
   const options=ruby(word,reading)
   options.classList.add('readings')
   term.append(options)
 }
 else if(reading.includes('[')){
   let offset=0
   for(const m of reading.matchAll(/([^\s\[\]]+)\[([^\[\]]+)\]/gu)){
      term.append(reading.slice(offset,m.index).trim(),ruby(m[1],m[2]))
      offset=m.index+m[0].length
   }
   term.append(reading.slice(offset).trim())
   if(normalize(plain(term))!==normalize(word))term.textContent=word
 }else{
   // Plain readings: leave shared kana at either end outside ruby.
   let start=0,end=0
   while(start<word.length&&word[start]===reading[start])start++
   while(end<word.length-start&&word.at(-1-end)===reading.at(-1-end))end++
   const base=word.slice(start,word.length-end),kana=reading.slice(start,reading.length-end)
   if(!base||!kana||field.querySelector('ruby')||kana.length>Math.max(8,base.length*5))term.textContent=word
   else term.append(word.slice(0,start),ruby(base,kana),word.slice(word.length-end))
 }
 if(word.length>5)term.classList.add('long')
 return term
}

// Anki bracket ruby also occurs inside example fields with inline emphasis.
// Change text nodes only, leaving ordinary brackets, existing ruby and sounds alone.
function example(node){
 const walker=document.createTreeWalker(node,NodeFilter.SHOW_TEXT)
 const nodes=[]
 while(walker.nextNode())nodes.push(walker.currentNode)
 for(let index=nodes.length-1;index>=0;index--){
   const text=nodes[index]
   if(text.parentElement?.closest('ruby,rt,rp'))continue
   // Anki's separator can land just outside an emphasis tag.
   if(index&&/^[一-龯々㐀-䶿ヶ]+\[[ぁ-ゖァ-ヺー・]+\]/u.test(text.nodeValue))
      nodes[index-1].nodeValue=nodes[index-1].nodeValue.replace(/ $/,'')
   const parts=[],s=text.nodeValue
   let last=0
   for(const m of s.matchAll(/ ?([一-龯々㐀-䶿ヶ]+)\[([ぁ-ゖァ-ヺー・]+)\]/gu)){
      parts.push(s.slice(last,m.index),ruby(m[1],m[2]))
      last=m.index+m[0].length
   }
   if(last)text.replaceWith(...parts,s.slice(last))
 }
 return node
}
// Translation and keyword decks test recall in the opposite direction to
// mined words. Their Japanese fields are the answer, even with examples on.
function recallCue(card){
 if(!card.front||!(card.kind==='kanji'||card.front.includes('ig-prompt')))return
 const doc=DOMPurify.sanitize(card.front,{RETURN_DOM_FRAGMENT:true,
   ALLOWED_TAGS:['main','div','span','b','i','br'],ALLOWED_ATTR:['class','lang'],ALLOW_DATA_ATTR:false})
 const sentence=doc.querySelector('.ig-prompt[lang="en"]')
 const keyword=card.kind==='kanji'&&doc.querySelector('.front .medium')
 const text=(sentence||keyword)?.textContent?.trim()
 if(!text)return
 const cue=el('div',sentence?'recall english':'recall keyword',text)
 cue.lang='en'
 return cue
}

function formatImportedAnswer(body){
 // Some imported answers repeat the entire dictionary above the sentence.
 // Keep the full entry under details and show just the first gloss up top.
 const repeated=body.querySelector('.ig-word-translation .yomitan-glossary')
 if(repeated){
   const full=body.querySelector('.ig-details .ig-primary .yomitan-glossary')
   if(full&&full.textContent.trim()===repeated.textContent.trim()){
     const list=repeated.querySelector('.gloss-sc-ul,.glossary-content ul[lang="en"],ul.glossary-list')
     const gloss=list?Array.from(list.children,item=>item.textContent.trim()).filter(Boolean).slice(0,4).join('; '):
       repeated.querySelector('.glossary-content.text > span.text')?.textContent.trim()
     if(gloss)repeated.replaceWith(gloss)
   }
 }
 // Preserve a legacy flattened word table without letting it bury the media.
 const translation=body.querySelector('.ig-translation')
 const text=translation?.textContent||''
 const heading='WordReadingRomajiMeaning'
 const table=text.indexOf(heading)
 const grammar=text.indexOf('Grammar:',table)
 if(table>0&&grammar>table&&translation.childElementCount===0){
   const extra=el('details','ig-details breakdown')
   extra.append(el('summary','','Word breakdown and grammar'),el('p','',text.slice(table+heading.length,grammar)),el('p','',text.slice(grammar)))
   translation.textContent=text.slice(0,table).trim()
   const details=body.querySelector('.ig-details')
   if(details)details.before(extra)
   else body.append(extra)
 }
}

export function front(card,prefs){
 const cue=recallCue(card)
 if(cue)return cue
 const result=el('article','prompt')
 result.append(wordNode(card,prefs.furigana))
 if(prefs.example&&card.sentence){
   const sentence=el('div','example')
   sentence.lang='ja'
   sentence.append(example(clean(card.sentence,true)))
   if(!prefs.furigana)sentence.querySelectorAll('rt,rp').forEach(n=>n.remove())
   result.append(sentence)
 }
 return result
}
export function cardView(api){
 const urls=new Set()
 let audio,generation=0,playback=0,tracks=[]
 function pause(){
    playback++
    if(audio){audio.pause();audio.removeAttribute('src');audio=null}
    globalThis.speechSynthesis?.cancel()
 }
 function stop(){
    generation++
    pause()
    tracks=[]
    for(const url of urls)URL.revokeObjectURL(url)
    urls.clear()
 }
 // Play the visible side in template order. Starting another request supersedes
 // downloads and queued ended/error callbacks from the previous playback.
 function play(items){
    if(!items.length||document.hidden)return
    pause()
    const id=playback
    let index=0
    const current=()=>id===playback&&!document.hidden
    async function next(){
       if(!current()||index>=items.length)return
       const track=items[index++]
       let done=false
       const finish=failed=>{
          if(!current()||done)return
          done=true
          track.button.textContent=failed?'Retry':'▶'
          queueMicrotask(next)
       }
       try{
          if(track.reading){
             const speech=new SpeechSynthesisUtterance(track.reading)
             speech.lang=track.locale.replace('_','-')
             speech.onend=()=>finish(false)
             speech.onerror=()=>finish(true)
             speechSynthesis.speak(speech)
          }else{
             const src=track.src||await track.load()
             if(!current())return
             if(!src)throw Error('Missing recording')
             track.src=src
             audio=new Audio(src)
             audio.onended=()=>finish(false)
             audio.onerror=()=>finish(true)
             await audio.play()
          }
       }catch{finish(true)}
    }
    next()
 }
 const replay=()=>play(tracks)
 async function render(card,prefs,answer,target){
   stop()
   const gen=generation
   const active=()=>gen===generation
   const imported=card.front||''
   target.classList.toggle('paper',!imported||imported.includes('front-vocab')||imported.includes('ig-prompt'))
   // A cloze card's raw word can include the hidden answer. Always use the
   // imported question markup for this card type, including older packs.
   const cloze=!answer&&imported&&/class=["'][^"']*\bcloze\b/i.test(imported)
   if(!answer&&!cloze){
     const prompt=front(card,prefs)
     const plainRecall=prompt.classList.contains('recall')&&!/\[(sound|tts):|<audio\b/i.test(imported)
     if(!prefs.original||!imported||plainRecall){target.append(prompt);return}
   }
   const body=el('article','answer card')
   body.lang='ja'
   if(!answer||card.back){
     body.append(clean(answer?card.back:card.front))
     if(answer)formatImportedAnswer(body)
     else if(body.querySelector('.ig-front-word'))body.querySelector('.def-header')?.remove()
   }
   else{
     body.append(wordNode(card,true))
     for(const [cls,text] of [['meaning',card.meaning],['example',card.sentence],['translation',card.translation]]){
       if(!text)continue
       const block=el('div',cls)
       block.append(cls==='example'?example(clean(text)):clean(text))
       body.append(block)
     }
     // The senders may attach the frame, word and clip in different orders.
     // Only resolve field tags that point to recordings attached to this card.
     const controls=el('div','ig-audio')
     for(const [label,tag] of [['Word',card.wordAudio],['Sentence',card.sentenceAudio]]){
       if(!tag||body.textContent.includes(tag)||controls.textContent.includes(tag))continue
       if(card.media?.some(m=>m.mime.startsWith('audio/')&&tag==='[sound:'+m.name+']'))
          controls.append(el('span','',label+' '+tag))
     }
     if(controls.childElementCount)body.append(controls)
     for(const m of card.media||[]){
       if(m.mime.startsWith('image/')){
         if([...body.querySelectorAll('img')].some(img=>img.getAttribute('src')===m.name))continue
         const img=el('img')
         img.setAttribute('src',m.name)
         body.append(img)
       }else if(m.mime.startsWith('audio/')&&!body.textContent.includes('[sound:'+m.name+']'))body.append('[sound:'+m.name+']')
     }
     if(card.source)body.append(el('p','source',card.source))
   }
   // No imported scripts or style sheets. Only the resolved local blob URL ever reaches a live image.
   const images=[]
   for(const img of body.querySelectorAll('img')){
     const name=img.getAttribute('src')
     img.removeAttribute('src')
     if(name)images.push([img,name])
     else img.remove()
   }
   const resolve=async name=>{
      const blob=await api.media(card,name)
      if(!active())return null
      const link=URL.createObjectURL(blob)
      urls.add(link)
      return link
   }
   const recordings=body=>{
     const items=[]
     for(const item of body.querySelectorAll('audio')){
        const src=item.getAttribute('src')||item.querySelector('source[src]')?.getAttribute('src')
        if(src)item.replaceWith('[sound:'+src+']')
     }
     const walker=document.createTreeWalker(body,NodeFilter.SHOW_TEXT)
     const textNodes=[]
     while(walker.nextNode())textNodes.push(walker.currentNode)
     for(const node of textNodes){
       const text=node.nodeValue,parts=[]
       let last=0
       for(const match of text.matchAll(/\[(?:sound:([^\]]+)|tts:([a-zA-Z_-]+):([^\]]+))\]/gi)){
         const [,file,locale,reading]=match
         const button=el('button','sound','▶')
         button.setAttribute('aria-label',file?'Play recording '+(items.length+1):'Speak reading')
         const track={button,locale,reading,load:()=>resolve(file)}
         items.push(track)
         button.onclick=()=>{if(active())play([track])}
         parts.push(text.slice(last,match.index),button)
         last=match.index+match[0].length
       }
       if(parts.length)node.replaceWith(...parts,text.slice(last))
     }
     return items
   }
   const side=recordings(body)
   // Anki's replay command may include the question, but automatic answer
   // playback only plays answer tags. A simplified prompt stays silent.
   tracks=answer&&prefs.original&&imported&&!prefs.skipQuestionOnReplay
     ?[...recordings(clean(imported)),...side]:side
   if(!answer&&!prefs.furigana)body.querySelectorAll('rt,rp,.ig-reading').forEach(n=>n.remove())
   target.append(body)
   if(prefs.autoplay)play(side)
   await Promise.all(images.map(async([img,name])=>{
      try{const url=await resolve(name);if(url)img.src=url}
      catch{if(active())img.replaceWith(el('span','muted','Image unavailable offline'))}
   }))
 }
 return {render,stop,pause,replay}
}
