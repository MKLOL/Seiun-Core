import {test} from 'node:test'
import assert from 'node:assert/strict'
import {blank,day,event,noteCard,queue,reconstruct} from '../src/engine.js'

const now=new Date(2027,0,15,12).getTime(),tomorrow=now+86400000
const card=(id,state=0,extra={})=>({
 id,word:id,deckId:'mined',position:1,due:state?now:0,state,reps:state?1:0,interval:state?1:0,lapses:0,
 ...(state?{lastReview:now-86400000,memory:{stability:2,stabilityFast:1,difficulty:5}}:{}),...extra,
})
const list=(n,type)=>Array.from({length:n},(_,i)=>card((type?'r':'n')+i,type,{position:i}))
function fixture(fresh=0,reviews=0,options={}){
 const doc=blank()
 Object.assign(doc.decks[0].options,options)
 doc.cards=[...list(fresh,0),...list(reviews,2)]
 return doc
}
const load=(doc,events=[],when=now)=>reconstruct(doc,[],events,when)
const get=(model,when=now,idx=0)=>queue(model,model.decks[idx],when)
const order=q=>q.next.map(c=>c.state===0?'N':c.state===2?'R':'L').join('')
const counts=q=>[q.fresh,q.learning,q.review]
const rate=(c,rating=4,time=now)=>event('rate',{card:c.id,rating,parent:c.head??null},time)

// Counts and sequences from a disposable Anki collection with the v3 scheduler.
test('mixing distributes new cards across reviews and survives rebuilding after every grade',()=>{
 for(const [n,r,expected] of [[1,1,'RN'],[2,1,'NRN'],[1,4,'RRNRR'],[3,3,'RNRNRN'],[2,6,'RRNRRNRR']]){
   const doc=fixture(n,r),events=[]
   for(let i=0;i<expected.length;i++){
     const q=get(load(doc,events))
     assert.equal(order(q),expected.slice(i))
     events.push(rate(q.next[0],4,now+i))
   }
 }
})
test('review cap also limits new cards unless explicitly ignored, including prior daily counts',()=>{
 for(const [cap,ignore,expected] of [[1,false,[0,0,1]],[3,false,[2,0,1]],[1,true,[4,0,1]]]){
   const doc=fixture(4,1,{reviewLimit:cap,newCardsIgnoreReviewLimit:ignore})
   assert.deepEqual(counts(get(load(doc))),expected)
 }
 const doc=fixture(7,2,{reviewLimit:7,newLimit:4})
 Object.assign(doc.decks[0],{studyDay:day(now),newToday:1,reviewToday:1,newLimitToday:6,reviewLimitToday:5})
 assert.deepEqual(counts(get(load(doc))),[1,0,2])
 assert.deepEqual(counts(get(load(doc,[],tomorrow),tomorrow)),[4,0,2])
})
test('legacy mining order, explicit options and per-deck sync overrides',()=>{
 const doc=fixture(2,2)
 doc.decks.push({id:'2',name:'Another',options:{}})
 const m=load(doc)
 assert.equal(order(get(m)),'RRNN')
 assert.equal(m.decks[1].options.newMix,0)
 doc.decks[0].options.newMix=0
 assert.equal(order(get(load(doc))),'RNRN')
 const setting=event('settings',{changes:{deckId:'mined',newMix:2}},now)
 m.apply(setting)
 assert.equal(order(get(m)),'NNRR')
 assert.equal(order(get(load(doc,[setting]))),'NNRR')
 assert.equal(m.decks[1].options.newMix,0)
})
test('intraday cards precede ordinary work and only learn ahead if it has run out',()=>{
 const doc=fixture(1)
 doc.cards.push(card('now',1),card('soon',3,{due:now+1200000}),card('late',1,{due:now+1201000}))
 const q=get(load(doc))
 assert.deepEqual(counts(q),[1,2,0])
 assert.deepEqual(q.next.map(c=>c.id),['now','n0'])
 doc.decks[0].options.reviewLimit=0
 doc.cards[1].suspended=true
 assert.deepEqual(get(load(doc)).next.map(c=>c.id),['soon'])
 doc.decks[0].options.learnAheadSecs=0
 assert.deepEqual(counts(get(load(doc))),[0,0,0])
 assert.equal(get(load(doc)).next.length,0)
})
test('due interday steps take review capacity and are not available early across rollover',()=>{
 const doc=fixture(1,2,{reviewLimit:2})
 doc.cards.push(card('due',1,{ankiQueue:3}),card('tomorrow',3,{interday:true,due:now+86400000}))
 const model=load(doc)
 assert.deepEqual(counts(get(model)),[0,1,1])
 assert.equal(order(get(model)),'RL')
 model.apply(rate(model.cards.get('due')))
 assert.deepEqual(counts(get(model)),[0,0,1])
 assert.equal(model.decks[0].reviewUsed,1)
 const late=new Date(2027,0,16,3,56).getTime()
 const fresh=fixture(1)
 const e=rate(fresh.cards[0],3,late)
 const early=get(load(fresh,[e],late),late)
 assert.equal(early.next.length,0)
 assert.equal(early.learning,0)
 assert.equal(early.later.length,1)
 assert.equal(get(load(fresh,[e],tomorrow),tomorrow).learning,1)
})
test('bury siblings by note, unbury explicitly, preserve undo and the next day',()=>{
 const doc=fixture(4,0,{buryNew:true})
 for(const [i,c] of doc.cards.entries())Object.assign(c,{noteId:String(i>>1),ordinal:i%2})
 const m=load(doc)
 const ids=m=>get(m).next.map(c=>c.id)
 assert.deepEqual(ids(m),['n0','n2'])
 const grade=rate(m.cards.get('n0'))
 m.apply(grade)
 assert.equal(get(m).buried,1)
 assert.deepEqual(ids(m),['n2'])
 const unbury=event('bury',{card:'n1',value:false},now+5)
 m.apply(unbury)
 assert.deepEqual(ids(m),['n2','n1'])
 const undo=event('undo',{target:unbury.id},now+10)
 assert.deepEqual(ids(load(doc,[grade,unbury,undo])),['n2'])
 assert.equal(get(load(doc,[grade],tomorrow),tomorrow).buried,0)
 assert.deepEqual(ids(load(doc,[grade,event('undo',{target:grade.id},now+10)])),['n0','n2'])
})
test('new and due siblings respect priority and leave future reviews alone',()=>{
 const doc=fixture(1,2,{buryNew:true,buryReviews:true})
 for(const c of doc.cards)c.noteId='same'
 doc.cards[2].due=tomorrow
 const model=load(doc)
 assert.deepEqual(counts(get(model)),[0,0,1])
 model.apply(rate(model.cards.get('r0')))
 assert.equal(get(model).buried,1)
 assert.equal(model.cards.get('r1').buriedUntil,null)
})
test('fresh mining notes have independent queues and keep their distinct audio roles',()=>{
 const doc=fixture(0,0,{buryNew:true})
 const make=id=>({v:1,id:id.repeat(64),word:'海',created:now,media:[],
   fields:{ExpressionAudio:'[sound:word]',SentenceAudio:'[sound:cue]'}})
 const c=noteCard(make('a'),doc)
 assert.equal(c.wordAudio,'[sound:word]')
 assert.equal(c.sentenceAudio,'[sound:cue]')
 const model=reconstruct(doc,[make('a'),make('b')],[],now)
 model.apply(rate(c))
 assert.equal(get(model).fresh,1)
})
test('parent deck combines descendants and respects limits at both levels',()=>{
 const doc=fixture(1,0,{newLimit:2})
 doc.decks.push({id:'child',name:'Mining::Words',options:{newLimit:1}})
 doc.cards.push(card('child1',0,{deckId:'child'}),card('child2',0,{deckId:'child'}))
 const m=load(doc)
 assert.deepEqual(m.decks[1].ancestorIds,['child','mined'])
 assert.equal(get(m).all.length,3)
 assert.equal(get(m).fresh,2)
 assert.equal(get(m,now,1).fresh,1)
 m.apply(rate(m.cards.get('child1')))
 assert.equal(get(m,now,1).fresh,0)
 assert.equal(get(m).fresh,1)
})
test('leech suspension repeats at half-threshold intervals after resuming, not on every miss',()=>{
 for(const lapses of [7,8,10,11]){
    const doc=fixture(0,1,{leechThreshold:8,suspendLeeches:true})
    doc.cards[0].lapses=lapses
    const c=load(doc,[rate(doc.cards[0],1)]).cards.get('r0')
    const suspended=[7,11].includes(lapses)
    assert.equal(!!c.suspended,suspended)
    assert.equal(!!c.tags?.includes('leech'),suspended)
 }
})
test('new gathering precedes sorting and same-day ordering is stable across replays',()=>{
 const doc=fixture(5,10,{newLimit:2,newGatherPriority:2,newMix:2})
 const q=get(load(doc))
 assert.deepEqual(q.next.slice(0,2).map(c=>c.id),['n4','n3'])
 assert.deepEqual(get(load(doc)).next,q.next)
 const ids=q=>q.next.filter(c=>c.state===2).map(c=>c.id)
 assert.notDeepEqual(ids(q),ids(get(load(doc,[],tomorrow),tomorrow)))
})
