#!/usr/bin/env node

// One JSON object per input line: {card, history: [{time, rating}], options}.
// Stdout contains one migrated card per line. Only anonymous counts and scores
// go to stderr. Score each answer using the state *before* that answer.
import {once} from 'node:events'
import {createInterface} from 'node:readline'
import {migrate} from '../src/schedule.js'

const args = process.argv.slice(2)
const calibrate = args.includes('--calibrate')
const from = Number(args.find(arg => arg.startsWith('--from='))?.slice(7) ?? 0)
if (!Number.isSafeInteger(from) || args.some(arg => arg !== '--calibrate' && !arg.startsWith('--from='))) {
  console.error('Usage: node importer/schedule.mjs [--calibrate] [--from=epoch_ms] < input.ndjson > cards.ndjson')
  process.exit(2)
}

function metrics() {
  return {n: 0, recall: 0, predicted: 0, brier: 0, logLoss: 0}
}
const groups = {all: metrics(), intraday: metrics(), dayOrLonger: metrics()}
function score(probability, recalled, elapsedDays, time) {
  if (time < from) return
  const observed = Number(recalled)
  const p = Math.max(1e-12, Math.min(1 - 1e-12, probability))
  for (const group of [groups.all, elapsedDays < 1 ? groups.intraday : groups.dayOrLonger]) {
    group.n++
    group.recall += observed
    group.predicted += p
    group.brier += (p - observed) ** 2
    group.logLoss -= Math.log(recalled ? p : 1 - p)
  }
}

const input = createInterface({input: process.stdin, crlfDelay: Infinity})
let lineNo = 0
const summary = {cards: 0, estimated: 0, new: 0}
try {
  for await (const line of input) {
    lineNo++
    if (!line.trim()) continue
    const {card, history, options} = JSON.parse(line)
    const migrated = migrate(card, history, options, calibrate ? score : null)
    if (!process.stdout.write(JSON.stringify(migrated) + '\n')) await once(process.stdout, 'drain')
    summary.cards++
    if (migrated.estimatedMemory) summary.estimated++
    if (migrated.state === 0) summary.new++
  }
  if (calibrate) {
    for (const group of Object.values(groups)) {
      for (const key of ['recall', 'predicted', 'brier', 'logLoss']) {
        group[key] = group.n ? group[key] / group.n : null
      }
    }
    console.error(JSON.stringify({...summary, fsrs: 7, from, groups}))
  }
} catch (error) {
  input.close()
  console.error('FSRS migration failed on line ' + lineNo + ' (' + error.name + '). Discard partial output.')
  process.exitCode = 1
}
