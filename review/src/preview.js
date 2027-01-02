import {noteCard,blank,defaults} from './engine.js'
import {cardView,el} from './cards.js'

// A lesson preview has no collection, native bridge, automatic playback or sync timers.
export function preview(main){
 document.querySelector('header').remove()
 document.querySelector('footer').remove()
 let view
 window.previewStudyCard=async(input,answer=true,files={})=>{
    view?.stop()
    main.replaceChildren()
    const note=typeof input==='string'?JSON.parse(input):input
    const card=noteCard(note,blank())
    const frame=el('section',answer?'side':'side question')
    view=cardView({media:async(_,name)=>{
       const file=card.media.find(m=>m.name===name)
       if(!file||!file.mime.match(/^(image|audio)\//))throw Error('No attachment')
       const bytes=Uint8Array.from(atob(file.data??files[name]),c=>c.charCodeAt(0))
       return new Blob([bytes],{type:file.mime})
    }})
    main.append(frame)
    main.scrollTop=0
    await view.render(card,{...defaults,autoplay:false},answer,frame)
    return true
 }
 window.addEventListener('pagehide',()=>view?.stop())
 document.addEventListener('visibilitychange',()=>{if(document.hidden)view?.pause()})
}
