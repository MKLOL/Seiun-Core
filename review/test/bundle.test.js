import assert from 'node:assert/strict'
import {spawnSync} from 'node:child_process'
import {existsSync,mkdirSync,mkdtempSync,readFileSync,rmSync,symlinkSync,writeFileSync} from 'node:fs'
import {tmpdir} from 'node:os'
import {join} from 'node:path'
import {test} from 'node:test'
import {fileURLToPath} from 'node:url'

test('the bundle check reports a missing or stale reviewer without writing it', t=>{
 const cwd=mkdtempSync(join(tmpdir(),'seiun-review-'))
 t.after(()=>rmSync(cwd,{recursive:true,force:true}))
 const run=(...args)=>spawnSync(process.execPath,[fileURLToPath(new URL('../build.js',import.meta.url)),...args],
                               {cwd,encoding:'utf8'})
 // Use the locked dependency licenses and a disposable page, never the shipped bundle.
 symlinkSync(fileURLToPath(new URL('../node_modules',import.meta.url)),join(cwd,'node_modules'),'junction')
 mkdirSync(join(cwd,'src'))
 writeFileSync(join(cwd,'src/app.js'),'document.title="Study"')
 const css=join(cwd,'src/style.css')
 writeFileSync(css,'body{color:black}')
 const page=join(cwd,'dist/study.html')
 assert.equal(run('--check').status,1)
 assert.equal(existsSync(join(cwd,'dist')),false)
 const built=run()
 assert.equal(built.status,0,built.stderr)
 const original=readFileSync(page)
 const fresh=run('--check')
 assert.equal(fresh.status,0,fresh.stderr)
 writeFileSync(css,'body{color:blue}')
 const stale=run('--check')
 assert.equal(stale.status,1)
 assert.match(stale.stderr,/npm run build/)
 assert.deepEqual(readFileSync(page),original)
})
