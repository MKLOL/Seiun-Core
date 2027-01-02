import {build} from 'esbuild'
import {mkdirSync,readFileSync,writeFileSync} from 'node:fs'
import {createHash} from 'node:crypto'
const js=(await build({entryPoints:['src/app.js'],bundle:true,format:'iife',write:false,minify:true,platform:'browser',target:['safari16','chrome100']})).outputFiles[0].text.replaceAll(/<\/script/gi,'<\\/script')
const hash=createHash('sha256').update(js).digest('base64')
const css=readFileSync('src/style.css','utf8')
const notices=['ts-fsrs','@open-spaced-repetition/srs-kit','idb','dompurify','fflate'].map(name=>
  name+'\n'+readFileSync('node_modules/'+name+'/LICENSE','utf8').trim()
).join('\n\n').replaceAll('&','&amp;').replaceAll('<','&lt;').replace(/[ \t]+$/gm,'')
mkdirSync('dist',{recursive:true})
writeFileSync('dist/study.html',`<!doctype html><html lang="en"><head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta http-equiv="Content-Security-Policy" content="default-src 'none';script-src 'sha256-${hash}';style-src 'unsafe-inline';img-src blob:;media-src blob:;connect-src 'self';font-src blob:;base-uri 'none';form-action 'none'">
<title>Seiun · Study</title><style>${css}</style></head><body>
<header><button id="back" aria-label="Back">‹</button><span id="decks"></span><h1 id="title">Decks</h1><button id="undo" hidden>Undo</button><button id="sync">Sync</button><button id="settings">Settings</button></header>
<div hidden role="status" id="notice"></div><main id="main"></main><footer id="buttons"></footer>
<template id="third-party-licenses">${notices}</template><script>${js}</script></body></html>`)
