import {preview,studyDayStart} from './schedule.js'

export const defaults={furigana:true,example:false,original:false,autoplay:true}
export const blank=()=>({v:1,cards:[],media:{},decks:[{id:'mined',name:'Mining',options:{newLimit:20,reviewLimit:200,rollover:4}}],defaultDeck:'mined',offline:[]})
export function day(now,hour=4){
 const d=new Date(studyDayStart(now,hour))
 return [d.getFullYear(),String(d.getMonth()+1).padStart(2,'0'),String(d.getDate()).padStart(2,'0')].join('-')
}
export function noteCard(note,collection){
 const f=note.fields??{}
 const word=note.word?.trim()
 if(note.v!==1||!word||!Number.isFinite(note.created)||!Array.isArray(note.media)||!/^([0-9a-f]{64})$/.test(note.id))throw Error('Invalid card')
 const ruby=f.ExpressionFurigana?.trim()
 const reading=ruby&&ruby!==word?ruby:note.reading||f.ExpressionReading||''
 const deckId=collection.decks.find(d=>d.name===note.deck)?.id??collection.defaultDeck
 return {id:'m-'+note.id,deckId,word,reading,
   meaning:note.meaning||f.MainDefinition||f.Glossary||f.Meaning||'',sentence:f.SentenceFurigana||f.Sentence||note.sentence||'',
   translation:f.SentenceTranslation||f.Translation||'',source:f.DocumentTitle||note.source,media:note.media,created:note.created,
   position:note.created,interval:0,state:0,due:0,reps:0,lapses:0}
}

export function reconstruct(collection,notes,events,now=Date.now()){
 const decks=collection.decks.map(d=>({...d,options:{...d.options},studied:0,newUsed:0,reviewUsed:0}))
 const byId=new Map(decks.map(d=>[d.id,d]))
 for(const d of decks)if(d.studyDay===day(now,d.options.rollover)){
   d.newUsed=d.newToday||0;d.reviewUsed=d.reviewToday||0
 }
 const cards=new Map(collection.cards.map(c=>[c.id,{...c,buriedUntil:c.buried?byId.get(c.deckId)?.studyDay:null}]))
 for(const note of notes){
    const c=noteCard(note,collection)
    cards.set(c.id,c)
 }
 const sorted=[...events].sort((a,b)=>a.time-b.time||a.id.localeCompare(b.id))
 // Resolve leaf undo requests from newest to oldest. A surviving successor on a
 // second device depends on its parent, even if an offline undo arrived later.
 const targets=new Set(sorted.filter(e=>e.type==='undo').map(e=>e.target))
 const undone=new Set(),parents=new Set()
 for(let i=sorted.length-1;i>=0;i--){
    const e=sorted[i]
    if(targets.has(e.id)&&!parents.has(e.id)&&['rate','bury','suspend'].includes(e.type)){
       undone.add(e.id)
    }else if(e.type==='rate'&&e.parent&&[1,2,3,4].includes(e.rating))parents.add(e.parent)
 }
 const prefs={...defaults},accepted=[],conflicts=[]
 function apply(e){
    if(undone.has(e.id)||e.type==='undo')return
    if(e.type==='settings'){
      for(const k of Object.keys(defaults))if(typeof e.changes?.[k]==='boolean')prefs[k]=e.changes[k]
      return
    }
    const c=cards.get(e.card)
    if(!c)return
    const d=byId.get(c.deckId)
    if(e.type==='suspend'){c.suspended=!!e.value;accepted.push(e);return}
    if(e.type==='bury'){c.buriedUntil=day(e.time,d.options.rollover);accepted.push(e);return}
    if(e.type!=='rate'||![1,2,3,4].includes(e.rating))return
    // A second device answering the same presentation must not double the interval.
    if((c.head||null)!==(e.parent||null)){conflicts.push(e);return}
    const next=preview(c,e.time,d.options)[e.rating-1].card
    // A timezone change cannot silently reroll a previously accepted interval.
    if(Number.isSafeInteger(e.due)&&e.due>e.time&&Number.isFinite(e.interval)&&e.interval>0){
      next.due=e.due;next.interval=e.interval
    }
    if(day(e.time,d.options.rollover)===day(now,d.options.rollover)){
      d.studied++
      if(c.state===0)d.newUsed++
      if(c.state===2)d.reviewUsed++
    }
    if(e.rating===1&&next.lapses>c.lapses&&d.options.leechThreshold>0&&next.lapses>=d.options.leechThreshold&&d.options.suspendLeeches)
        next.suspended=true
    cards.set(e.card,{...next,head:e.id})
    accepted.push(e)
 }
 for(const e of sorted)apply(e)
 // A local grade follows the state on screen. Avoid replaying years of answers per tap.
 const days=new Map(decks.map(d=>[d.options.rollover,day(now,d.options.rollover)]))
 const expired=()=>[...days].some(([hour,date])=>day(Date.now(),hour)!==date)
 return {cards,decks,prefs,accepted,conflicts,apply,expired}
}

export function queue(model,d,now=Date.now()){
 const current=day(now,d.options.rollover)
 const all=[...model.cards.values()].filter(c=>c.deckId===d.id)
 const live=all.filter(c=>!c.suspended&&(!c.buriedUntil||c.buriedUntil<current))
 const due=(a,b)=>a.due-b.due||a.id.localeCompare(b.id)
 const newCards=live.filter(c=>c.state===0).sort((a,b)=>a.position-b.position||a.id.localeCompare(b.id))
 const learning=live.filter(c=>[1,3].includes(c.state)).sort(due)
 const review=live.filter(c=>c.state===2&&c.due<=now).sort(due)
 const rv=review.slice(0,Math.max(0,(d.options.reviewLimit??200)-d.reviewUsed))
 const fresh=newCards.slice(0,Math.max(0,(d.options.newLimit??20)-d.newUsed))
 const later=learning.filter(c=>c.due>now)
 const ready=learning.filter(c=>c.due<=now)
 const next=[...ready,...rv,...fresh]
 // Anki's 20 minute learn-ahead applies only after the ordinary queues are exhausted.
 if(!next.length&&later.length&&later[0].due-now<=1200000)next.push(later[0])
 const cutoff=studyDayStart(now,d.options.rollover,1)
 return {all,live,review:rv.length,learning:learning.filter(c=>c.due<cutoff).length,fresh:fresh.length,next,later,
    limited:rv.length<review.length||fresh.length<newCards.length}
}
export function undoable(model,id){
 if(!id)return
 const seen=new Set()
 for(let i=model.accepted.length-1;i>=0;i--){
   const e=model.accepted[i]
   if(e.id===id)return seen.has(e.card)?undefined:e
   seen.add(e.card)
 }
}
export function nextReview(c,d,now){return preview(c,now,d.options)}
export function event(type,data,now=Date.now()){
 return {v:1,id:crypto.randomUUID(),time:now,type,...data}
}
