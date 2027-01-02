// Anonymous local time split. Train only on the earlier 80%, then score before each later answer.
import {readFileSync,writeFileSync} from 'node:fs'
import {FSRSBindingItem,FSRSBindingReview,computeParameters} from '@open-spaced-repetition/binding'
import {migrate} from '../src/schedule.js'
const [input,out]=process.argv.slice(2)
const {cards,decks}=JSON.parse(readFileSync(input))
const selected={}
for (const deck of decks) {
 const rows=cards.filter(c=>c.deckId===deck.id&&c.state&&c.history.length>1)
 const times=rows.flatMap(c=>c.history.slice(1).map(r=>r.time)).sort((a,b)=>a-b)
 if(times.length<1500) continue
 const from=times[Math.floor(.8*times.length)]
 const train=[]
 for(const c of rows){
   const hist=[]
   for(const [i,r] of c.history.entries()){
     if(r.time>=from) break
     hist.push(new FSRSBindingReview(r.rating,i?(r.time-c.history[i-1].time)/86400000:0))
     if(i) train.push(new FSRSBindingItem(hist))
   }
 }
 const weights=await computeParameters(train,{modelVersion:"FSRS-7",enableShortTerm:true,numRelearningSteps:1})
 if(weights.length!==34||!weights.every(Number.isFinite))throw Error('Invalid FSRS-7 model')
 function score(w){
   let n=0,loss=0,long=0,nDay=0,brier=0
   for(const c of rows)migrate(c,c.history,{weights:w},(p,hit,days,t)=>{
      if(t<from)return
      const e=-Math.log(Math.max(1e-10,hit?p:1-p))
      n++;loss+=e;brier+=(p-Number(hit))**2
      if(days>=1){long+=e;nDay++}
   })
   return {n,loss:loss/n,brier:brier/n,dayLoss:long/nDay,nDay}
 }
 const baseline=score(undefined), fitted=score(weights)
 const keep=fitted.loss<baseline.loss && fitted.brier<baseline.brier && fitted.nDay>=100 && fitted.dayLoss<baseline.dayLoss
 console.log(JSON.stringify({train:train.length,baseline,fitted,keep}))
 if(keep)selected[deck.id]=weights
}
writeFileSync(out,JSON.stringify(selected),{mode:0o600})
