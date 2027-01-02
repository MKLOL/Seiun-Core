// The model owns the two stability traces, difficulty, recall and raw intervals.
// The reader owns Anki-style steps and when a day-based review becomes available.
import { FSRS7Model, FSRS7_DEFAULT_WEIGHTS } from 'ts-fsrs/models/fsrs-7'
import { withFuzzing } from 'ts-fsrs/middlewares'

const DAY = 86_400_000
const NEW = 0, LEARNING = 1, REVIEW = 2, RELEARNING = 3
const AGAIN = 1, HARD = 2, GOOD = 3, EASY = 4
const defaultModel = FSRS7Model.create({config: {weights: FSRS7_DEFAULT_WEIGHTS}})

const models=new WeakMap()
function modelFor({weights}) {
  // A 21-parameter Anki preset is a different model. Never pad or reinterpret it.
  if (!weights || weights.length === 0) return defaultModel
  if(!models.has(weights))models.set(weights, FSRS7Model.create({config:{weights},clip:false}))
  return models.get(weights)
}

function checkTime(time) {
  if (!Number.isSafeInteger(time) || !Number.isFinite(new Date(time).valueOf())) {
    throw new RangeError('Expected a timestamp in milliseconds')
  }
}

function checkState(state) {
  if (![NEW, LEARNING, REVIEW, RELEARNING].includes(state)) throw new RangeError('Invalid card state')
}

function validMemory(m) {
  return m && [m.stability, m.stabilityFast].every(s => Number.isFinite(s) && s > 0) &&
    Number.isFinite(m.difficulty) && m.difficulty >= 1 && m.difficulty <= 10
}

// Match fsrs-rs 7.0.0 memory_state_from_sm2 for an interval-only record.
// Solve for the stability whose recall at that interval matches the historical rate.
// This is an explicit fallback. It cannot recover a missing review history.
function estimateMemory(model, card, options) {
  const s90 = card.data?.s
  const hasS90 = Number.isFinite(s90) && s90 > 0
  const days = hasS90 ? s90 : card.interval
  if (!Number.isFinite(days) || days <= 0) throw new Error('Learned card lacks history and interval')
  const target = hasS90 ? 0.9 : options.historicalRetention ?? 0.9
  if (!(target > 0 && target < 1)) throw new RangeError('Invalid historical retention')
  let low = Math.log(model.bounds.sMin)
  let high = Math.log(model.bounds.sMax)
  let state
  for (let n = 0; n < 40; n++) {
    const mid = (low + high) / 2
    const stability = Math.exp(mid)
    state = {stability, stabilityFast: Math.max(model.bounds.sMin, 0.8 * stability), difficulty: 5}
    if (model.forgettingCurve(state, days) < target) low = mid
    else high = mid
  }
  return state
}

/**
 * Import scheduling state without changing the queue or due dates. The caller supplies
 * answer events since the last reset, excluding previews, manual edits and reschedules.
 * Elapsed time for FSRS-7 is fractional, including multiple reviews in the same day.
 * An optional callback scores predictions before revealing each observed answer.
 */
export function migrate(card, history = [], options = {}, onPrediction) {
  checkState(card.state)
  if (card.state === NEW) return {...card, memory: null, lastReview: null}
  const model = modelFor(options)
  if (!history.length) {
    const known = validMemory(card.memory)
    const memory = known ? card.memory : estimateMemory(model, card, options)
    const interval = card.interval > 0 ? card.interval : card.data?.s
    const lastReview = Number.isSafeInteger(card.lastReview) && card.lastReview > 0
      ? card.lastReview : Math.round(card.due - interval * DAY)
    checkTime(lastReview)
    return known ? {...card, lastReview} : {...card, memory, lastReview, estimatedMemory: true}
  }
  let memory = null, lastReview = null
  for (const {time, rating} of history) {
    checkTime(time)
    if (lastReview != null && time < lastReview) throw new RangeError('Review history is out of order')
    if (![AGAIN, HARD, GOOD, EASY].includes(rating)) throw new RangeError('Invalid review rating')
    const elapsedDays = lastReview == null ? 0 : (time - lastReview) / DAY
    if (memory && onPrediction) {
      onPrediction(model.forgettingCurve(memory, elapsedDays), rating !== AGAIN, elapsedDays, time)
    }
    memory = model.step({memoryState: memory, elapsedDays, rating})
    lastReview = time
  }
  return {...card, memory, lastReview, reps: card.reps ?? history.length}
}

function checkRollover(rollover) {
  if (!Number.isInteger(rollover) || rollover < 0 || rollover > 23) throw new RangeError('Invalid rollover hour')
}

// A date alone parses as UTC. Including the rollover time keeps it local, even
// on a daylight-saving transition. Reject normalized dates such as February 30.
export function dueAt(dayString, rollover = 4) {
  checkRollover(rollover)
  if (typeof dayString !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(dayString)) return null
  const due = new Date(dayString + 'T' + String(rollover).padStart(2, '0') + ':00:00')
  const [year, month, date] = dayString.split('-').map(Number)
  if (due.getFullYear() !== year || due.getMonth() + 1 !== month || due.getDate() !== date) return null
  return due.valueOf()
}

// Use local calendar arithmetic for the queue. A daylight-saving day may be 23 or 25 hours.
export function studyDayStart(nowMs, rollover = 4, offsetDays = 0) {
  checkTime(nowMs)
  checkRollover(rollover)
  const d = new Date(nowMs)
  const anchor = day => new Date(d.getFullYear(), d.getMonth(), day, rollover).valueOf()
  const today = d.getDate()
  return anchor(today + offsetDays - (nowMs < anchor(today) ? 1 : 0))
}

function learningStep(card, rating, steps) {
  if (!steps.length || rating === EASY) return null
  if (rating === AGAIN) return {step: 0, minutes: steps[0]}
  if (card.state === REVIEW) return null
  const index = Math.min(steps.length - 1, card.step ?? 0)
  if (rating === GOOD) {
    if (index + 1 === steps.length) return null
    return {step: index + 1, minutes: steps[index + 1]}
  }
  // Hard repeats the current step except for the initial step, where it lies
  // between Again and Good. A single 10-minute relearn step gives 15 minutes.
  if (index > 0) return {step: index, minutes: steps[index]}
  const first = steps[0]
  let minutes = steps.length > 1 ? (first + steps[1]) / 2 : Math.min(first * 1.5, first + 1440)
  if (minutes > 1440) minutes = Math.round(minutes / 1440) * 1440
  return {step: 0, minutes}
}

// Anki uses compact, rounded intervals on the answer buttons. A '<' means
// the card can appear early if the rest of the queue runs out.
export function intervalLabel(seconds,learnAheadSecs=1200) {
  if(seconds<3600)return (seconds<learnAheadSecs?'<':'')+(seconds<60?seconds+'s':Math.round(seconds/60)+'m')
  const oneDecimal=x=>Math.round(x*10)/10
  if(seconds<86400)return (seconds<learnAheadSecs?'<':'')+oneDecimal(seconds/3600)+'h'
  const days=seconds/86400
  if(days<365/12)return Math.round(days)+'d'
  return days<365?oneDecimal(days*12/365)+'mo':oneDecimal(days/365)+'y'
}

export function retrievability(card,now,options) {
  if(!validMemory(card.memory)||!Number.isSafeInteger(card.lastReview))return 0
  return modelFor(options).forgettingCurve(card.memory,Math.max(0,now-card.lastReview)/DAY)
}

function stepDue(now, minutes, rollover, learnAheadSecs) {
  const seconds = Math.max(1, Math.floor(minutes * 60))
  const due = now + seconds * 1000
  if (due >= studyDayStart(now, rollover, 1)) {
    const start = studyDayStart(due, rollover)
    const day = new Date(start)
    const current = new Date(studyDayStart(now, rollover))
    const ordinal = d => Date.UTC(d.getFullYear(), d.getMonth(), d.getDate()) / DAY
    const days = ordinal(day) - ordinal(current)
    return {due: start, interval: days, interday:true, label:intervalLabel(days*86400)}
  }
  return {due, interval: seconds * 1000 / DAY, interday:false, label:intervalLabel(seconds,learnAheadSecs)}
}

/**
 * Return Again, Hard, Good, Easy in button order. Commit the chosen card verbatim
 * so that pressing a button cannot reroll its interval. All dates are epoch ms.
 */
export function preview(card, nowMs, options = {}) {
  checkTime(nowMs)
  checkState(card.state)
  const {retention = 0.9, maxInterval = 36500, rollover = 4, fuzz = true} = options
  const relearn = card.state === RELEARNING || card.state === REVIEW
  const steps = relearn ? options.relearningSteps ?? [10] : options.learningSteps ?? [1, 10]
  if (!Array.isArray(steps) || steps.some(v => !Number.isFinite(v) || v <= 0)) {
    throw new RangeError('Learning steps must be positive minutes')
  }
  if (!Number.isInteger(maxInterval) || maxInterval < 1) throw new RangeError('Invalid maximum interval')
  const model = modelFor(options)
  const memoryState = card.state === NEW ? null : card.memory
  if (card.state !== NEW && !validMemory(memoryState)) throw new Error('Migrate this card before reviewing')
  if (memoryState) checkTime(card.lastReview)
  const elapsedDays = memoryState ? Math.max(0, nowMs - card.lastReview) / DAY : 0
  const reps = (card.reps ?? 0) + 1
  const seed = String(card.id) + ':' + reps
  let priorReviewInterval = 0
  return [AGAIN, HARD, GOOD, EASY].map(rating => {
    const memory = model.step({memoryState, elapsedDays, rating})
    const raw = model.nextInterval(memory, retention)
    let learning = learningStep(card, rating, steps)
    // With manual steps disabled, let the model pick short-term intervals.
    if (!steps.length && rating !== EASY && raw < 0.5 && (card.state !== REVIEW || rating === AGAIN)) {
      learning = {step: 0, minutes: Math.max(1, raw * 1440)}
    }
    const lapse = card.state === REVIEW && rating === AGAIN
    const next = {...card, memory, lastReview: nowMs, reps, lapses: (card.lapses ?? 0) + Number(lapse)}
    if (learning) {
      const {due, interval, label, interday} = stepDue(nowMs, learning.minutes, rollover, options.learnAheadSecs)
      const state = relearn ? RELEARNING : LEARNING
      return {card: {...next, due, interval, state, interday, step: learning.step}, label}
    }
    // Fuzz spreads cohorts over neighboring days without changing memory or
    // making repeated previews unstable. Keep passing buttons ordered up to the cap.
    const days = withFuzzing(Math.min(maxInterval, raw), Math.floor(card.interval ?? 0),
      {enableFuzz: fuzz, fractionalDays: false, maximumInterval: maxInterval}, seed)
    const interval = Math.min(maxInterval, Math.max(1, days, priorReviewInterval + 1))
    if (rating !== AGAIN) priorReviewInterval = interval
    const due = studyDayStart(nowMs, rollover, interval)
    return {card: {...next, due, interval, state: REVIEW, interday:false, step: 0}, label: intervalLabel(interval*86400)}
  })
}
