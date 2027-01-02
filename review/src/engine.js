import {preview,studyDayStart,retrievability} from './schedule.js'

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
 return {id:'m-'+note.id,deckId,word,reading,wordAudio:f.ExpressionAudio,sentenceAudio:f.SentenceAudio,
   meaning:note.meaning||f.MainDefinition||f.Glossary||f.Meaning||'',sentence:f.SentenceFurigana||f.Sentence||note.sentence||'',
   translation:f.SentenceTranslation||f.Translation||'',source:f.DocumentTitle||note.source,media:note.media,created:note.created,
   position:note.created,interval:0,state:0,due:0,reps:0,lapses:0}
}

const interday=c=>(c.state===1||c.state===3)&&(c.interday??(c.ankiQueue===3))
const buryable=(c,o)=>c.state===0?o.buryNew:c.state===2?o.buryReviews:interday(c)&&o.buryLearning

export function reconstruct(collection,notes,events,now=Date.now()){
 const decks=collection.decks.map(d=>{
   // The first multi-deck import omitted the mining deck's after-reviews preference.
   const legacyMix=collection.decks.length>1&&d.id===collection.defaultDeck?1:0
   return {...d,options:{newMix:legacyMix,...d.options},studied:0,newUsed:0,reviewUsed:0,interdayUsed:0}
 })
 const byId=new Map(decks.map(d=>[d.id,d]))
 const names=new Map(decks.map(d=>[d.name,d.id]))
 for(const d of decks){
   d.ancestorIds=[d.id]
   for(let name=d.name;name?.includes('::');){
     name=name.slice(0,name.lastIndexOf('::'))
     if(names.has(name))d.ancestorIds.push(names.get(name))
   }
   d.parentId=d.ancestorIds[1]??null
   if(d.studyDay===day(now,d.options.rollover)){
     d.newUsed=d.newToday||0;d.reviewUsed=d.reviewToday||0
   }
 }
 const cards=new Map(collection.cards.map(c=>[c.id,{...c,buriedUntil:c.buried?byId.get(c.deckId)?.studyDay:null}]))
 for(const note of notes){
    const c=noteCard(note,collection)
    cards.set(c.id,c)
 }
 // Only imported cards have Anki note IDs. Mining two unrelated words must
 // never couple their queues just because both lack a note ID.
 const siblings=new Map()
 if(decks.some(({options:o})=>o.buryNew||o.buryReviews||o.buryLearning)){
   for(const c of collection.cards)if(c.noteId){
     if(!siblings.has(c.noteId))siblings.set(c.noteId,[])
     siblings.get(c.noteId).push(c.id)
   }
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
      const deck=byId.get(e.changes?.deckId)
      if(deck&&[0,1,2].includes(e.changes.newMix))deck.options.newMix=e.changes.newMix
      return
    }
    const c=cards.get(e.card)
    if(!c)return
    const d=byId.get(c.deckId)
    if(e.type==='suspend'){c.suspended=!!e.value;accepted.push(e);return}
    if(e.type==='bury'){c.buriedUntil=e.value===false?null:day(e.time,d.options.rollover);accepted.push(e);return}
    if(e.type!=='rate'||![1,2,3,4].includes(e.rating))return
    // A second device answering the same presentation must not double the interval.
    if((c.head||null)!==(e.parent||null)){conflicts.push(e);return}
    const next=preview(c,e.time,d.options)[e.rating-1].card
    // A timezone change cannot silently reroll a previously accepted interval.
    if(Number.isSafeInteger(e.due)&&e.due>e.time&&Number.isFinite(e.interval)&&e.interval>0){
      next.due=e.due;next.interval=e.interval
    }
    const date=day(e.time,d.options.rollover)
    if(next.state===1||next.state===3)next.interday=day(next.due,d.options.rollover)!==date
    if(date===day(now,d.options.rollover)){
      for(const id of d.ancestorIds){
        const deck=byId.get(id)
        deck.studied++
        if(c.state===0)deck.newUsed++
        if(c.state===2||interday(c))deck.reviewUsed++
        if(interday(c))deck.interdayUsed++
      }
    }
    for(const id of siblings.get(c.noteId)||[]){
      const sibling=cards.get(id)
      if(id!==c.id&&!sibling.suspended&&sibling.due<=e.time&&buryable(sibling,d.options))sibling.buriedUntil=date
    }
    const threshold=d.options.leechThreshold??8
    if(threshold>0&&next.lapses>c.lapses&&next.lapses>=threshold&&
       (next.lapses-threshold)%Math.ceil(threshold/2)===0){
      next.tags=[...new Set([...(c.tags||[]),'leech'])]
      if(d.options.suspendLeeches)next.suspended=true
    }
    cards.set(e.card,{...next,head:e.id})
    accepted.push(e)
 }
 for(const e of sorted)apply(e)
 // A local grade follows the state on screen. Avoid replaying years of answers per tap.
 const days=new Map(decks.map(d=>[d.options.rollover,day(now,d.options.rollover)]))
 const expired=()=>[...days].some(([hour,date])=>day(Date.now(),hour)!==date)
 return {cards,decks,prefs,accepted,conflicts,apply,expired}
}

// Merge evenly spaced positions in each queue, preferring reviews on ties.
// Include earlier draws so rebuilding after each tap preserves the mix.
function mix(base,extra,order,used,extraUsed){
 if(order===1)return base.concat(extra)
 if(order===2)return extra.concat(base)
 const result=[],a=base.length+used+1,b=extra.length+extraUsed+1
 let i=0,j=0
 while(i<base.length&&j<extra.length){
   if((used+i+1)*b<=(extraUsed+j+1)*a)result.push(base[i++])
   else result.push(extra[j++])
 }
 return result.concat(base.slice(i),extra.slice(j))
}

// Same-day ties should not expose the order in which cards were added. Give
// each card a repeatable daily position instead of reshuffling on each redraw.
function shuffleKey(date,id){
 let n=0
 for(const c of date+id)n=Math.imul(n^c.charCodeAt(0),16777619)
 n=Math.imul(n^(n>>>16),0x45d9f3b)
 return (n^(n>>>16))>>>0
}

export function queue(model,d,now=Date.now()){
 const o=d.options,current=day(now,o.rollover)
 const members=new Map(model.decks.filter(deck=>deck.ancestorIds.includes(d.id)).map(deck=>[deck.id,deck]))
 const all=[...model.cards.values()].filter(c=>members.has(c.deckId))
 const live=all.filter(c=>!c.suspended&&(!c.buriedUntil||c.buriedUntil<current))
 const buried=all.filter(c=>!c.suspended&&c.buriedUntil>=current).length
 const due=(a,b)=>a.due-b.due
 const rank=new Map()
 const random=id=>{
   if(!rank.has(id))rank.set(id,shuffleKey(current,id))
   return rank.get(id)
 }
 const shuffle=(a,b)=>random(a.id)-random(b.id)
 const byDeck=(a,b)=>members.get(a.deckId).name.localeCompare(members.get(b.deckId).name)
 const byNote=(a,b)=>random(a.noteId||a.id)-random(b.noteId||b.id)
 const ordinal=(a,b)=>(a.ordinal??0)-(b.ordinal??0)
 const position=(a,b)=>a.position-b.position||a.id.localeCompare(b.id)
 const gather=[(a,b)=>byDeck(a,b)||position(a,b),position,(a,b)=>position(b,a),byNote,shuffle,
   (a,b)=>byDeck(a,b)||byNote(a,b)]
 const display=[ordinal,null,(a,b)=>ordinal(a,b)||shuffle(a,b),(a,b)=>byNote(a,b)||ordinal(a,b),shuffle]
 const byInterval=(a,b)=>a.interval-b.interval
 const byEase=(a,b)=>(b.memory?.difficulty??0)-(a.memory?.difficulty??0)
 const recall=c=>retrievability(c,now,members.get(c.deckId).options)
 const overdue=c=>(now-c.due)/Math.max(1,c.interval)
 const reviewOrder=[due,(a,b)=>due(a,b)||byDeck(a,b),(a,b)=>byDeck(a,b)||due(a,b),byInterval,
   (a,b)=>byInterval(b,a),byEase,(a,b)=>byEase(b,a),(a,b)=>recall(a)-recall(b),shuffle,
   (a,b)=>a.id.localeCompare(b.id),(a,b)=>b.id.localeCompare(a.id),(a,b)=>recall(b)-recall(a),
   (a,b)=>overdue(b)-overdue(a)][o.reviewOrder]??due

 // Intraday learning ignores daily limits. Due interday steps use review
 // capacity first. A selected parent also respects each child's limits.
 const budgets=new Map()
 for(const [id,deck] of members){
    const today=current===deck.studyDay
    const maxReviews=(today?deck.reviewLimitToday:null)??deck.options.reviewLimit??200
    const maxNew=(today?deck.newLimitToday:null)??deck.options.newLimit??20
    budgets.set(id,{reviews:maxReviews-deck.reviewUsed,fresh:maxNew-deck.newUsed,used:deck.newUsed})
 }
 const seen=new Set()
 let limited=false
 function take(c){
   const deck=members.get(c.deckId)
   if(c.noteId&&seen.has(c.noteId)&&buryable(c,deck.options))return false
   const line=deck.ancestorIds.filter(id=>members.has(id)).map(id=>budgets.get(id))
   const fresh=c.state===0
   if(line.some(b=>fresh?b.fresh<=0||(!o.newCardsIgnoreReviewLimit&&b.reviews<=b.used):b.reviews<=0)){
     limited=true
     return false
   }
   for(const b of line)if(fresh){b.fresh--;b.used++}else b.reviews--
   if(c.noteId)seen.add(c.noteId)
   return true
 }
 const learning=live.filter(c=>c.state===1||c.state===3).sort(due)
 const today=learning.filter(c=>!interday(c))
 for(const c of today)if(c.noteId)seen.add(c.noteId)
 const across=learning.filter(c=>interday(c)&&c.due<=now).filter(take)
 const rv=live.filter(c=>c.state===2&&c.due<=now).sort((a,b)=>reviewOrder(a,b)||shuffle(a,b)).filter(take)
 const fresh=live.filter(c=>c.state===0).sort(gather[o.newGatherPriority]??gather[0]).filter(take)
 const order=display[o.newSortOrder??0]
 if(order)fresh.sort(order)
 const reviews=mix(rv,across,o.interdayLearningMix,d.reviewUsed-d.interdayUsed,d.interdayUsed)
 const ready=today.filter(c=>c.due<=now)
 const next=ready.concat(mix(reviews,fresh,o.newMix,d.reviewUsed,d.newUsed))
 const later=learning.filter(c=>c.due>now)
 const ahead=today.filter(c=>c.due>now&&c.due-now<=(o.learnAheadSecs??1200)*1000)
 if(!next.length&&ahead.length)next.push(ahead[0])
 return {all,live,buried,review:rv.length,learning:ready.length+ahead.length+across.length,
   fresh:fresh.length,next,later,limited}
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
