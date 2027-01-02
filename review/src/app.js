import {preview} from './preview.js'
import {connect,request} from './store.js'
import {day,reconstruct,queue,nextReview,gradeEvent,event,undoable} from './engine.js'
import {el,cardView} from './cards.js'
const $=id=>document.getElementById(id)
const main=$('main'),bar=$('buttons'),notice=$('notice'),sync=$('sync')
let api,view,session,model,deckId,showing,flipped=false,locked=false,browsing=false,mode='home',syncing,dirty=false
let revision=0,saving,query='',fontLoaded=false
const undoStack=[]
const canUndo=()=>undoable(model,undoStack.at(-1))
let mediaStatus='',refreshBrowse
function mediaMessage(message){
 mediaStatus=message
 const status=$('offline')
 if(status)status.textContent=message
}
function mediaLabel(){
 const label=el('p','status',mediaStatus)
 label.id='offline'
 label.setAttribute('role','status')
 return label
}
const labels=['Again','Hard','Good','Easy']
const button=(label,click,cls='')=>{
 const b=el('button',cls,label)
 b.onclick=click
 return b
}
const announce=text=>{notice.textContent=text;notice.hidden=!text}
function screen(name,title,previous){
 mode=name
 if(name!=='review')footerTap=null
 refreshBrowse=null
 main.replaceChildren()
 bar.replaceChildren()
 main.scrollTop=0
 $('title').textContent=title
 const back=$('back')
 back.hidden=!previous
 back.onclick=previous||null
 $('decks').hidden=!!previous
 $('settings').hidden=name==='settings'
 $('undo').hidden=!canUndo()||name==='settings'
 view?.stop()
}
function update(data){
 session=data
 model=reconstruct(data.doc,data.notes,data.events)
 while(undoStack.length&&!canUndo())undoStack.pop()
 $('undo').hidden=!canUndo()||mode==='settings'
 if(!fontLoaded&&data.doc.media['_NotoSerifJP.otf']){
    fontLoaded=true
    api.media({},'_NotoSerifJP.otf').then(b=>b.arrayBuffer())
      .then(buffer=>new FontFace('Deck Mincho',buffer).load()).then(f=>document.fonts.add(f)).catch(()=>{fontLoaded=false})
 }
}
const counts=(q,card)=>{
 const box=el('div','counts')
 for(const [name,val] of [['new',q.fresh],['learning',q.learning],['review',q.review]]){
    const value=el('span',val?name:'zero',String(val))
    if(card&&name===(card.state===0?'new':card.state===2?'review':'learning')){
       value.setAttribute('aria-current','true')
       value.setAttribute('aria-label',name+' cards remaining, '+val)
    }
    box.append(value)
 }
 return box
}
const cardCount=n=>n.toLocaleString()+(n===1?' card':' cards')
function home(){
 if(!model)return
 deckId=null;showing=null;browsing=false
 screen('home','Decks',globalThis.SeiunCards?()=>request('close'):null)
 const table=el('section','decklist')
 const header=el('div','row labels')
 header.append(el('span','','Deck'))
 const types=el('div','counts')
 for(const [label,cls] of [['New','new'],['Learn','learning'],['Due','review']])types.append(el('span',cls,label))
 header.append(types)
 table.append(header)
 let due=0
 for(const deck of model.decks){
    const q=queue(model,deck)
    // Anki hides its unused built-in Default deck once another deck exists.
    if(deck.id==='1'&&!q.all.length&&model.decks.length>1&&!model.decks.some(d=>d.parentId===deck.id))continue
    const row=button('',()=>overview(deck.id),'row deck')
    const name=el('div','deckname',deck.name)
    name.append(el('small','',cardCount(q.all.length)))
    row.append(name,counts(q))
    if(!deck.parentId)due+=q.fresh+q.review+q.learning
    table.append(row)
 }
 main.append(table)
 const total=cardCount(model.cards.size)
 main.append(el('p','status',total+' · '+due.toLocaleString()+' scheduled today'),mediaLabel())
 if(!model.cards.size)main.append(el('p','status','Tap + on a dictionary entry to add your first card.'))
 if(model.conflicts.length)main.append(el('p','status','Two devices graded the same card. Study kept the longer review history, or the first answer for a tie.'))
 bar.append(button('Browse',()=>browse(),'secondary'),button('Study now',()=>overview(model.decks.find(d=>queue(model,d).next.length)?.id||model.decks[0].id,true),'primary'))
}
function overview(id,start=false){
 deckId=id;showing=null;browsing=false
 const d=model.decks.find(d=>d.id===id)
 if(!d)return home()
 const q=queue(model,d)
 if(start&&q.next.length)return study(q.next[0])
 screen('overview',d.name,home)
 const block=el('section','overview')
 block.append(el('h2','',d.name))
 for(const [label,value,color] of [['New',q.fresh,'new'],['Learning',q.learning,'learning'],['To review',q.review,'review']]){
    const row=el('div','line')
    row.append(el('span','',label),el('strong',color,String(value)))
    block.append(row)
 }
 block.append(el('p','muted','FSRS-7 · '+Math.round(100*(d.options.retention??.9))+'% desired retention'))
 const order=el('label','line','New cards')
 const select=el('select')
 for(const label of ['Mix with reviews','After reviews','Before reviews'])select.add(new Option(label))
 select.selectedIndex=d.options.newMix??0
 select.onchange=async()=>{
    select.disabled=true
    const newMix=select.selectedIndex
    if(!await save(model.action('settings',{changes:{deckId:id,newMix}})))select.selectedIndex=d.options.newMix??0
    select.disabled=false
    if(mode==='overview'&&deckId===id)overview(id)
 }
 order.append(select)
 block.append(order)
 if(q.buried){
    block.append(button('Unbury ('+q.buried+')',async()=>{
       const at=Date.now()
       const hidden=q.all.filter(c=>!c.suspended&&c.buriedUntil>=day(at,d.options.rollover))
       if(hidden.length&&await save(hidden.map(c=>model.action('bury',{card:c.id,value:false},at)))&&mode==='overview'&&deckId===id)overview(id)
    },'text'))
 }
 if(!q.next.length){
    block.append(el('h3','','Caught up for now'))
    if(q.later[0])block.append(el('p','muted','Next learning card at '+new Date(q.later[0].due).toLocaleString()))
    if(q.limited)block.append(el('p','muted','Daily limit reached'))
 }
 main.append(block)
 bar.append(button('Browse',()=>browse(),'secondary'),q.next.length?button('Study now',()=>overview(id,true),'primary'):button('Decks',home,'primary'))
}
// A second tap at the same spot can land on the control that just replaced
// Show answer (or a grade). Don't delay the first tap or keyboard shortcuts.
let footerTap
function reviewTap(run){
 return e=>{
    if(e.detail>0){
       const {clientX:x,clientY:y,timeStamp:t}=e
       if(footerTap&&footerTap.answer!==flipped&&t-footerTap.t<240&&Math.hypot(x-footerTap.x,y-footerTap.y)<24)return
       footerTap={x,y,t,answer:flipped}
    }
    run()
 }
}
function study(c,answer=false,inspect=false){
 showing=c;flipped=answer;browsing=inspect
 const d=model.decks.find(d=>d.id===c.deckId)
 screen('review',d.name,inspect?browse:()=>overview(deckId))
 if(!inspect){
   const top=el('div','review-top')
   const selected=model.decks.find(deck=>deck.id===deckId)??d
   top.append(counts(queue(model,selected),c),button('Bury',()=>change('bury'),'text'),button('Suspend',()=>change('suspend',{value:true}),'text'))
   main.append(top)
 }
 const frame=el('section',answer?'side':'side question')
 main.append(frame)
 const prefs={...model.prefs,skipQuestionOnReplay:d.options.skipQuestionOnReplay,autoplay:!inspect&&model.prefs.autoplay&&d.autoplay!==false}
 view.render(c,prefs,answer,frame).catch(()=>announce('The card could not load. Return to Decks and sync again.'))
 if(inspect){
   bar.append(button(c.suspended?'Unsuspend':'Suspend',()=>change('suspend',{value:!c.suspended}),'secondary'),button('Back to browse',browse,'primary'))
 }else if(answer){
   const choices=nextReview(c,d,Math.max(Date.now(),(c.lastReview||0)+1))
   choices.forEach((v,i)=>{
     const b=button('',reviewTap(()=>rate(i)),'grade g'+i)
     b.append(el('small','',v.label),el('span','',labels[i]))
     bar.append(b)
   })
 }else{
   frame.onclick=e=>{
     if(!e.target.closest('button,a,summary,input,textarea,select,[contenteditable]')&&!window.getSelection()?.toString())study(c,true)
   }
   bar.append(button('Show answer',reviewTap(()=>study(c,true)),'primary'))
 }
}
async function save(e){
 if(locked)return false
 locked=true
 try{
   saving=api.record(e)
   await saving
   revision++
   if(e.type==='undo'||Array.isArray(e)||model.expired())update(await api.snapshot())
   else model.apply(e)
   if(e.type&&e.type!=='undo'&&e.type!=='settings'){
      undoStack.push(e.id)
      if(undoStack.length>100)undoStack.shift()
   }
   announce('Saved on this device · Syncing…')
   push()
   return true
 }catch{announce('Could not save. Keep this card open and free some storage.');return false}
 finally{locked=false;saving=null}
}
let pushing
function push(){
 dirty=true
 if(pushing)return
 pushing=(async()=>{
   try{
     while(dirty){dirty=false;await api.flush()}
     announce('')
   }catch{announce('Saved offline · Tap Sync to retry')}
   finally{pushing=null}
 })()
}
async function rate(index){
 if(mode!=='review'||!flipped||browsing||locked)return
 const card=showing
 // A card can stay flipped for minutes, or across the study-day boundary.
 const deck=model.decks.find(d=>d.id===card.deckId)
 if(!await save(gradeEvent(card,deck,index+1)))return
 if(showing===card)overview(deckId,true)
 else refreshScreen()
}
async function change(type,data={}){
 const card=showing
 if(!card||!await save(model.action(type,{card:card.id,...data})))return
 if(showing!==card)refreshScreen()
 else if(browsing)browse()
 else overview(deckId,true)
}
async function undo(){
 const last=canUndo()
 if(!last)return
 if(await save(event('undo',{target:last.id}))){
    const c=model.cards.get(last.card)
    const d=model.decks.find(d=>d.id===c?.deckId)
    // Undo the last card of a session directly from the completion screen.
    if((mode==='review'||mode==='overview')&&!browsing&&d&&d.ancestorIds.includes(deckId)){
       if((last.type==='rate'&&(c.head??null)!==(last.parent??null))||model.accepted.some(e=>e.id===last.id)||c.suspended||c.buriedUntil>=day(Date.now(),d.options.rollover))overview(deckId)
       else study(c)
    }else refreshScreen()
 }
}
function browse(){
 showing=null;browsing=true
 screen('browse','Browse',deckId?()=>overview(deckId):home)
 const search=el('input','search')
 search.type='search'
 search.placeholder='Search words, meanings or sentences'
 search.value=query
 const results=el('section','results')
 const draw=(limit=75)=>{
   query=search.value
   const q=query.toLowerCase().trim()
   const permitted=new Set(model.decks.filter(d=>!deckId||d.id===deckId||d.ancestorIds?.includes(deckId)).map(d=>d.id))
   const matches=[...model.cards.values()].filter(c=>permitted.has(c.deckId)&&(!q||[c.word,c.reading,c.meaning,c.sentence,c.source].some(s=>s?.toLowerCase().includes(q))))
   results.replaceChildren(el('p','muted',matches.length.toLocaleString()+(matches.length===1?' match':' matches')))
   let offset=0
   function page(count=75){
     for(const c of matches.slice(offset,offset+count)){
        const b=button('',()=>study(c,true,true),'line item')
        b.append(el('span','',c.word),el('small','',c.suspended?'Suspended':!c.state?'New':new Date(c.due).toLocaleDateString()))
        results.append(b)
     }
     offset+=count
     if(offset<matches.length){
       const more=button('Show more',()=>{more.remove();page()},'text')
       results.append(more)
     }
   }
   page(limit)
 }
 search.oninput=()=>draw()
 refreshBrowse=()=>{
    const scroll=main.scrollTop
    draw(Math.max(75,results.querySelectorAll('.item').length))
    main.scrollTop=scroll
 }
 main.append(search,results)
 draw()
}
function settings(){
 showing=null
 screen('settings','Study settings',home)
 const section=el('section','panel')
 section.append(el('h2','','Card front'))
 for(const [k,title] of [['furigana','Show furigana'],['example','Show example sentence'],['original','Use original imported front'],['autoplay','Play audio automatically']]){
   const row=el('label','line')
   const input=el('input')
   input.type='checkbox';input.dataset.preference=k;input.checked=model.prefs[k]
   input.disabled=model.prefs.original&&k==='example'
   input.onchange=async()=>{
      const value=input.checked
      if(!await save(model.action('settings',{changes:{[k]:value}})))input.checked=!value
      if(k==='original')settings()
   }
   row.append(el('span','',title),input)
   section.append(row)
 }
 const duplicateRow=el('label','line')
 const duplicate=el('input')
 duplicate.type='checkbox';duplicate.id='duplicates'
 duplicate.checked=session.duplicates
 duplicate.onchange=async()=>{
    const enabled=duplicate.checked
    duplicate.disabled=true
    try{
       await api.setDuplicates(enabled)
       revision++
       session.duplicates=enabled
       announce('Saved to Book Sync')
    }catch{
       duplicate.checked=session.duplicates
       announce('Could not confirm the change. Sync and try again.')
    }finally{duplicate.disabled=false}
 }
 duplicateRow.append(el('span','','Allow duplicate cards'),duplicate)
 section.append(el('h2','mining','Adding cards'),duplicateRow,
   el('p','muted','Applies to all connected apps. Each copy keeps its own media and schedule.'))
 section.append(el('p','muted','Your original deck settings control new cards, review limits and retention.'))
 section.append(el('h2','mining','Offline study'),mediaLabel(),
   el('p','muted','Sync saves card text, pictures and audio on this device. Leave Study open until it says Ready offline. After reconnecting, open Study to sync any offline reviews.'))
 main.append(section)
}
function refreshScreen(){
 if(mode==='home'||mode==='loading')home()
 else if(mode==='overview'&&document.activeElement?.tagName!=='SELECT')overview(deckId)
 else if(mode==='browse')refreshBrowse()
 else if(mode==='settings'){
    for(const input of main.querySelectorAll('[data-preference]')){
       const name=input.dataset.preference
       input.checked=model.prefs[name]
       input.disabled=model.prefs.original&&name==='example'
    }
    if(!$('duplicates').disabled)$('duplicates').checked=session.duplicates
 }
 else if(mode==='review'&&showing){
    const c=model.cards.get(showing.id)
    const unavailable=!browsing&&c&&(c.suspended||(c.buriedUntil&&c.buriedUntil>=day(Date.now(),model.decks.find(d=>d.id===c.deckId).options.rollover)))
    if(!c||unavailable||c.head!==showing.head||c.suspended!==showing.suspended||c.buriedUntil!==showing.buriedUntil){
       if(browsing)browse()
       else overview(deckId)
       announce('That card changed on another device.')
    }
 }
}
async function refresh(){
 if(syncing)return syncing
 sync.disabled=true
 sync.textContent='Syncing…'
 syncing=(async()=>{
    try{
      if(!api){
        api=await connect()
        view=cardView(api)
        const cached=await api.snapshot()
        if(cached.doc.cards.length||cached.notes.length){
           mediaMessage(cached.offline.missing.length?'Some media is missing · Sync to finish':'Ready offline')
           update(cached);home()
        }
      }
      // Rollover and due learning cards must work without a server reply.
      if(model&&!locked){
        if(model.expired()){
           const current=revision,local=await api.snapshot()
           if(!locked&&current===revision)update(local)
        }
        if(!locked&&(mode==='home'||mode==='overview')&&document.activeElement?.tagName!=='SELECT')refreshScreen()
      }
      let version=revision,data,offline=false
      try{data=await api.sync()}
      catch{
         // A failed note or preference download must not hide grades that
         // have already made it into the local database.
         data=await api.snapshot()
         if(!model&&!data.doc.cards.length&&!data.notes.length)throw Error('No offline collection')
         offline=true
      }
      // A local grade may have committed after sync read its snapshot.
      while(locked||version!==revision){
        if(saving)await saving
        version=revision
        data=await api.snapshot()
      }
      update(data)
      announce(data.pending?'Saved offline · Tap Sync to retry':'')
      refreshScreen()
      if(offline){
         mediaMessage(data.offline.missing.length?'Some media is missing · Sync to finish':'Ready offline')
         announce('Offline · Reviews are saved on this device')
         return
      }
      if(model.cards.size){
        try{
          if(data.offline.missing.length){
             await api.offline((n,total)=>mediaMessage('Saving offline media · '+Math.floor(100*n/total)+'%'))
          }
          mediaMessage('Ready offline')
        }catch{mediaMessage('Media incomplete · Check storage and tap Sync to retry')}
      }else mediaMessage('')
    }catch{
      announce(model?'Offline · Reviews are saved on this device':'Can’t load cards. Check Book Sync and tap Sync to retry.')
    }finally{sync.disabled=false;sync.textContent='Sync';syncing=null}
 })()
 return syncing
}
if(location.hash==='#preview'||document.querySelector('meta[name="seiun-mode"][content="preview"]')){
 preview(main)
}else{
// Keep the report action available even if Study cannot connect to Book Sync.
if(globalThis.SeiunCards){
 const menu=el('dialog'),more=button('⋮',()=>{
    menu.showModal()
    more.setAttribute('aria-expanded','true')
 })
 more.id='more'
 more.setAttribute('aria-label','More options')
 more.setAttribute('aria-haspopup','dialog')
 more.setAttribute('aria-expanded','false')
 menu.id='reportMenu'
 menu.setAttribute('aria-label','Study options')
 menu.onclose=()=>more.setAttribute('aria-expanded','false')
 menu.onclick=e=>{if(e.target===menu)menu.close()}
 const report=button('Report a bug',()=>{
    menu.close()
    more.blur()
    // Let the WebView paint the unobscured card before the native screenshot.
    requestAnimationFrame(()=>requestAnimationFrame(()=>{
       const failed=()=>announce('Couldn’t open the bug reporter. Try again.')
       request('report').then(opened=>{if(!opened)failed()},failed)
    }))
 })
 report.id='report'
 menu.append(report)
 $('settings').after(more,menu)
}
$('undo').onclick=()=>{$('undo').blur();undo()}
$('settings').onclick=()=>{if(model)settings()}
sync.onclick=refresh
document.addEventListener('keydown',e=>{
 if(e.repeat||e.defaultPrevented||e.isComposing||e.altKey||$('reportMenu')?.open||locked||
    e.target.closest('input,textarea,select,[contenteditable]'))return
 const key=e.key
 if(e.ctrlKey||e.metaKey){
    if(key==='z'&&!e.shiftKey&&canUndo()&&mode!=='settings'){e.preventDefault();undo()}
    return
 }
 if(e.shiftKey&&key!=='@')return
 if(key==='u'&&canUndo()&&mode!=='settings'){e.preventDefault();undo();return}
 if(mode!=='review'||browsing)return
 if(key===' '||key==='Enter'){
    if(e.target.closest('button,summary,a'))return
    e.preventDefault()
    if(flipped)rate(2)
    else study(showing,true)
 }else if(['1','2','3','4'].includes(key)){
    e.preventDefault()
    if(flipped)rate(Number(key)-1)
 }else if(key==='r'||key==='F5'){
    e.preventDefault()
    view.replay()
 }else if(key==='-'){
    e.preventDefault()
    change('bury')
 }else if(key==='@'){
    e.preventDefault()
    change('suspend',{value:true})
 }
})
document.addEventListener('visibilitychange',()=>{if(!document.hidden)refresh();else view?.pause()})
window.addEventListener('online',refresh)
window.addEventListener('focus',()=>{if(model&&mode!=='review')refresh()})
setInterval(()=>{if(!document.hidden&&model&&!locked&&!syncing)refresh()},90000)
screen('loading','Decks')
main.append(el('p','status','Opening your decks…'))
refresh()
}
