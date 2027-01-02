import test from 'node:test'
import assert from 'node:assert/strict'
import {spawnSync} from 'node:child_process'
import {fileURLToPath} from 'node:url'
import {migrate, preview, studyDayStart,intervalLabel} from '../src/schedule.js'

const DAY = 86_400_000, MINUTE = 60_000
const now = new Date(2027, 0, 1, 12).getTime()
const fresh = Object.freeze({id: 'card', state: 0, due: 0})
const reviewed = Object.freeze({id: 'test', state: 2, due: now, interval: 4, reps: 17, lapses: 2})

function checkMemory(memory, expected) {
  const actual = [memory.stability, memory.difficulty, memory.stabilityFast]
  actual.forEach((value, i) => {
    assert.ok(Math.abs(value - expected[i]) < 0.000002 * Math.max(1, expected[i]), value + ' vs ' + expected[i])
  })
}

test('mixed learning, lapse, relearning and fractional-day answers match fsrs-rs 7.0.0', () => {
  // Independent reference from FSRS::default().memory_state(...) followed by
  // next_states_with_elapsed_days(Some(state), 0.92, 4.75) in the Rust crate.
  let t = now
  const history = [[1,0], [2,60], [3,330], [3,600], [3,1.25*86400], [3,5.25*86400],
    [1,11.5*86400], [3,600], [4,3.125*86400]].map(([rating,s]) => ({rating,time:t += s*1000}))
  const card = migrate(reviewed, history)
  checkMemory(card.memory, [5.048548, 8.831879, 56.729557])
  const buttons = preview(card, t + 4.75*DAY, {retention: 0.92, fuzz: false})
  assert.deepEqual(buttons.map(b => b.label), ['<10m','1d','2d','3d'])
  checkMemory(buttons[0].card.memory, [1.5477849, 9.640709, 0.6704468])
  checkMemory(buttons[1].card.memory, [7.7319913, 9.218806, 102.706505])
  checkMemory(buttons[2].card.memory, [9.242739, 8.74586, 131.34323])
  checkMemory(buttons[3].card.memory, [9.242739, 8.272914, 137.82716])
})

test('new steps, failed step, progression and one-step Hard', () => {
  const choices = preview(fresh, now)
  assert.deepEqual(choices.slice(0,3).map(b => b.label), ['<1m','<6m','<10m'])
  assert.deepEqual(choices.map(b => b.card.state), [1,1,1,2])
  assert.equal(choices[1].card.due, now + 330_000)
  const firstGood = choices[2].card
  const second = preview(firstGood, firstGood.due)
  assert.deepEqual(second.map(b => b.card.state), [1,1,2,2])
  assert.equal(second[0].card.step, 0)
  assert.equal(second[1].label, '<10m')
  assert.equal(second[2].card.reps, 2)
  assert.equal(second[2].card.id, fresh.id)
  assert.equal(preview(fresh, now, {learningSteps:[0.5]})[1].label, '<45s')
  assert.deepEqual(preview(fresh, now, {learningSteps:[2,5,12]}).slice(0,3).map(b => b.label), ['<2m','<4m','<5m'])
})

test('a review lapse counts once even after repeated failures in relearning', () => {
  const card = migrate(reviewed, [{rating:3,time:now - 4*DAY}])
  const lapse = preview(card, now)[0].card
  assert.equal(lapse.lapses, 3)
  assert.equal(lapse.state, 3)
  assert.equal(lapse.due, now + 10*MINUTE)
  const next = preview(lapse, lapse.due)
  assert.deepEqual(next.map(b => b.card.lapses), [3,3,3,3])
  assert.deepEqual(next.map(b => b.card.state), [3,3,2,2])
  assert.equal(next[1].label, '<15m')
})

test('migrating preserves due, repetitions, queue, deck options and the source record', () => {
  const card = {...reviewed, suspended:true, deck:'Archive', data:{s:0.7, d:3, dr:0.9}}
  const original = structuredClone(card)
  const imported = migrate(card, [{rating:3,time:now - DAY}, {rating:4,time:now}])
  for (const [key, value] of Object.entries(card)) assert.deepEqual(imported[key], value)
  assert.deepEqual(card, original)
  assert.equal(imported.lastReview, now)
  assert.ok(imported.memory.stabilityFast > 0)
  assert.equal(migrate(fresh, [{rating:1, time:now}]).memory, null)
})

test('fallback is marked and uses the Rust interval-only migration estimate', () => {
  const fallback = migrate({...reviewed, interval:5}, [])
  assert.equal(fallback.lastReview, now - 5*DAY)
  assert.equal(fallback.estimatedMemory, true)
  assert.ok(Math.abs(fallback.memory.stability - 5.5557466) < 0.0001)
  assert.deepEqual(migrate(fallback, []), fallback)
  assert.throws(() => migrate({state:2}, []))
})

test('local review day, short steps across rollover and DST', () => {
  const before = new Date(2027,0,1,3,59).valueOf()
  const boundary = new Date(2027,0,1,4).valueOf()
  assert.equal(studyDayStart(before), new Date(2026,11,31,4).valueOf())
  assert.equal(studyDayStart(boundary), boundary)
  assert.equal(preview(fresh, before)[2].card.due, boundary)
  assert.equal(preview(fresh, before, {rollover:6})[2].card.due, before + 10*MINUTE)
  const path = new URL('../src/schedule.js', import.meta.url).href
  const result = spawnSync(process.execPath, ['--input-type=module','-e',
    "import {studyDayStart} from '" + path + "'; for (const t of [new Date(2027,2,13,12),new Date(2027,10,6,12)]) console.log((studyDayStart(+t,4,1)-studyDayStart(+t))/3600000)"],
    {env:{...process.env,TZ:'America/New_York'}, encoding:'utf8'})
  assert.equal(result.status, 0)
  assert.equal(result.stdout.trim(), '23\n25')
})

test('determinism, max interval, retention, disabled steps and invalid records', () => {
  assert.deepEqual(preview(fresh, now), preview(fresh, now))
  assert.equal(preview(fresh, now, {maxInterval:2})[3].card.interval, 2)
  assert.ok(preview(fresh, now, {retention:0.95})[3].card.due < preview(fresh, now, {retention:0.9})[3].card.due)
  assert.equal(preview(fresh, now, {learningSteps:[]})[2].card.state, 2)
  assert.throws(() => preview(fresh, now, {weights:Array(21).fill(1)}))
  assert.throws(() => preview(fresh, now, {retention:1}))
  assert.throws(() => preview(reviewed, now))
  assert.throws(() => migrate(reviewed, [{rating:0,time:now}]))
  assert.throws(() => migrate(reviewed, [{rating:1,time:now},{rating:2,time:now-1000}]))
})

test('migration CLI separates anonymous calibration from output and hides bad input', () => {
  const path = fileURLToPath(new URL('../importer/schedule.mjs', import.meta.url))
  const history = [{time:now,rating:3},{time:now+MINUTE,rating:3},{time:now+2*DAY,rating:1}]
  const input = JSON.stringify({card:{...reviewed, id:'private-note'},history})
  const result = spawnSync(process.execPath,[path,'--calibrate','--from=' + (now+DAY)],{encoding:'utf8',input})
  assert.equal(result.status,0)
  assert.equal(JSON.parse(result.stdout).id,'private-note')
  assert.equal(result.stderr.includes('private-note'), false)
  const {all} = JSON.parse(result.stderr).groups
  assert.equal(all.n,1)
  assert.equal(all.recall,0)
  assert.ok(all.predicted > 0 && all.predicted < 1)
  assert.equal(all.brier,all.predicted**2)
  const invalid = spawnSync(process.execPath,[path],{encoding:'utf8',input:'private-note'})
  assert.equal(invalid.status,1)
  assert.equal(invalid.stderr.includes('private-note'), false)
})

test('missing review date uses the original interval, never the Unix epoch',()=>{
 const valid=migrate({...reviewed,lastReview:now-reviewed.interval*DAY})
 for(const lastReview of [undefined,null,0,-1,NaN]){
   const c=migrate({...reviewed,lastReview})
   assert.equal(c.lastReview,valid.lastReview)
   assert.deepEqual(preview(c,now),preview(valid,now))
 }
})

test('Anki answer labels round display only and respect learn ahead',()=>{
 assert.deepEqual([330,1200,5300,30*86400,31*86400,45*86400,366*86400].map(s=>intervalLabel(s)),
   ['<6m','20m','1.5h','30d','1mo','1.5mo','1y'])
 const hard=preview(fresh,now,{learnAheadSecs:0})[1]
 assert.equal(hard.label,'6m')
 assert.equal(hard.card.due,now+330000)
 assert.equal(hard.card.interday,false)
 assert.equal(preview(fresh,new Date(2027,0,1,3,59).getTime())[2].card.interday,true)
})
