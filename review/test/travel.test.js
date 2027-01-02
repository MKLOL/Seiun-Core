import {afterEach, test} from 'node:test'
import assert from 'node:assert/strict'
import {blank, gradeEvent, queue, reconstruct} from '../src/engine.js'
import {dueAt} from '../src/schedule.js'

const ny = 'America/New_York', tokyo = 'Asia/Tokyo'
const originalZone = process.env.TZ
afterEach(() => {
  if (originalZone === undefined) delete process.env.TZ
  else process.env.TZ = originalZone
})

function fresh() {
  const doc = blank()
  doc.cards = [{id:'card', deckId:'mined', state:0, due:0, reps:0, interval:0, lapses:0}]
  Object.assign(doc.decks[0].options, {maxInterval:2, fuzz:false, learnAheadSecs:0})
  return doc
}

function at(doc, events, time) {
  const model = reconstruct(doc, [], events, time)
  return queue(model, model.decks[0], time)
}

test('local rollover handles leap days and both DST changes without normalizing bad input', () => {
  process.env.TZ = ny
  assert.equal(dueAt('2028-02-29', 0), Date.parse('2028-02-29T00:00:00-05:00'))
  assert.equal(dueAt('2027-03-14') - dueAt('2027-03-13'), 23 * 3600000)
  assert.equal(dueAt('2027-11-07') - dueAt('2027-11-06'), 25 * 3600000)
  assert.equal(dueAt('2027-03-14', 2), Date.parse('2027-03-14T03:00:00-04:00'))
  assert.equal(dueAt('2027-11-07', 1), Date.parse('2027-11-07T01:00:00-04:00'))
  for (const invalid of [null, undefined, 0, '', '2027-1-2', '2027-01-01Z', '2027-02-29', '2027-13-01']) {
    assert.equal(dueAt(invalid), null)
  }
  for (const hour of [-1, 4.5, 24]) assert.throws(() => dueAt('2027-01-01', hour), RangeError)
})

for (const [from, to, answered, studyDay, dueDay, rollover] of [
  [ny, tokyo, '2027-03-12T20:00:00-05:00', '2027-03-12', '2027-03-14', '2027-03-14T04:00:00+09:00'],
  [tokyo, ny, '2027-11-05T09:00:00+09:00', '2027-11-05', '2027-11-07', '2027-11-07T04:00:00-05:00'],
]) {
  test('reviews keep their study and due dates from ' + from + ' to ' + to, () => {
    process.env.TZ = from
    const doc = fresh(), time = Date.parse(answered), due = Date.parse(rollover)
    const grade = gradeEvent(doc.cards[0], doc.decks[0], 4, time)
    assert.equal(grade.studyDay, studyDay)
    assert.equal(grade.dueDay, dueDay)
    assert.equal(grade.interval, 2)
    assert.notEqual(grade.due, due)
    process.env.TZ = to
    // The answer instant falls on a different study day at the destination.
    assert.equal(reconstruct(doc, [], [grade], time).decks[0].newUsed, 0)
    assert.equal(at(doc, [grade], due - 1).review, 0)
    const q = at(doc, [grade], due)
    assert.equal(q.review, 1)
    assert.equal(q.next[0].due, due)
    assert.equal(q.next[0].lastReview, time)
    assert.equal(q.next[0].interval, 2)
    process.env.TZ = from
    assert.equal(at(doc, [grade], grade.due).next[0].due, grade.due)
  })
}

test('a step crossing rollover in Tokyo waits for local rollover in New York', () => {
  process.env.TZ = tokyo
  const doc = fresh(), time = Date.parse('2027-01-16T03:56:00+09:00')
  const grade = gradeEvent(doc.cards[0], doc.decks[0], 3, time)
  assert.equal(grade.interday, true)
  assert.equal(grade.dueDay, '2027-01-16')
  process.env.TZ = ny
  const due = Date.parse('2027-01-16T04:00:00-05:00')
  assert.equal(at(doc, [grade], due - 1).learning, 0)
  assert.equal(at(doc, [grade], due).next[0].due, due)
})

test('a short step in New York keeps its exact instant even if it crosses rollover in Tokyo', () => {
  process.env.TZ = ny
  const doc = fresh(), time = Date.parse('2027-01-15T13:56:00-05:00')
  const grade = gradeEvent(doc.cards[0], doc.decks[0], 3, time)
  assert.equal(grade.interday, false)
  assert.equal(grade.dueDay, undefined)
  process.env.TZ = tokyo
  const due = time + 600000
  assert.equal(at(doc, [grade], due - 1).learning, 0)
  assert.equal(at(doc, [grade], due).next[0].due, due)
})

test('a full 24 hours can be intraday on a 25-hour study day', () => {
  process.env.TZ = ny
  const doc = fresh(), time = Date.parse('2027-11-06T04:20:00-04:00')
  doc.decks[0].options.learningSteps = [1440]
  const grade = gradeEvent(doc.cards[0], doc.decks[0], 1, time)
  assert.equal(grade.interval, 1)
  assert.equal(grade.interday, false)
  assert.equal(grade.dueDay, undefined)
  process.env.TZ = tokyo
  const due = Date.parse('2027-11-07T03:20:00-05:00')
  assert.equal(at(doc, [grade], due - 1).learning, 0)
  assert.equal(at(doc, [grade], due).next[0].due, due)
})

test('imported reviews and interday steps use the deck rollover, including legacy day numbers', () => {
  process.env.TZ = ny
  const doc = fresh(), due = Date.parse('2027-01-16T06:00:00+09:00')
  doc.decks[0].options.rollover = 6
  const review = {deckId:'mined', state:2, ankiQueue:2, ankiDue:123, due}
  doc.cards = [
    {...review, id:'legacy'},
    {...review, id:'explicit', dueDay:'2027-01-17'},
    {...review, id:'step', state:1, ankiQueue:3, dueDay:'2027-01-16'},
    {...review, id:'short', state:3, ankiQueue:1, ankiDue:due / 1000},
  ]
  const local = Date.parse('2027-01-16T06:00:00-05:00')
  assert.deepEqual(at(doc, [], local - 1).next.map(c => c.id), ['short'])
  const q = at(doc, [], local)
  assert.equal(q.review, 1)
  assert.equal(q.learning, 2)
  assert.deepEqual(q.all.map(c => c.due), [local, Date.parse('2027-01-17T06:00:00-05:00'), local, due])
  assert.ok(doc.cards.every(c => c.due === due))
})
