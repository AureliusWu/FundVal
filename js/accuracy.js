import { safeGetItem, safeSetItem } from './storage.js';
import { modelNoteForQuote, normalizeFundQuoteFreshness } from './runtime/quote-normalizer.js';

const KEY = 'fuyu_overseas_accuracy_v1';

function defaultStorage() {
  try { return globalThis.localStorage; }
  catch (_) { return null; }
}

export function normalizeAccuracyRows(value) {
  return Array.isArray(value)
    ? value.filter(row => row && typeof row === 'object' && !Array.isArray(row))
    : [];
}

export function loadAccuracy(storage = defaultStorage()) {
  try { return normalizeAccuracyRows(JSON.parse(safeGetItem(KEY, storage) || '[]')); }
  catch (_) { return []; }
}

export function saveAccuracy(rows, storage = defaultStorage()) {
  return safeSetItem(KEY, JSON.stringify(normalizeAccuracyRows(rows)), storage);
}

function measuredAccuracy(predicted, actual) {
  if (!Number.isFinite(predicted) || !Number.isFinite(actual)) return null;
  const error = predicted - actual;
  if (!Number.isFinite(error)) return null;
  return { error, direction_correct: Math.sign(predicted) === Math.sign(actual) };
}

export function recordPrediction(rows, prediction) {
  const normalized = normalizeAccuracyRows(rows);
  if (!prediction || typeof prediction !== 'object' || Array.isArray(prediction)) return normalized;
  const sameKey = row => row.code === prediction.code && row.prediction_date === prediction.prediction_date
    && row.model_version === prediction.model_version;
  const matching = normalized.filter(sameKey);
  const pending = { ...prediction, actual_change: null, error: null, direction_correct: null, settled_at: null };
  if (!matching.length) {
    normalized.push(pending);
  } else if (Number.isFinite(prediction.predicted_change) && !matching.some(row => Number.isFinite(row.predicted_change))) {
    // A legacy blank may occupy the key, but never replace a recorded observation.
    const incomplete = matching.find(row => row.actual_change == null && row.error == null
      && row.direction_correct == null && row.settled_at == null
      && row.target_nav_date === prediction.target_nav_date && row.base_nav_date === prediction.base_nav_date);
    if (incomplete) normalized[normalized.indexOf(incomplete)] = pending;
  }
  const grouped = new Map();
  normalized.forEach(row => { const list = grouped.get(row.code) || []; list.push(row); grouped.set(row.code, list); });
  return [...grouped.values()].flatMap(list => list.sort((a,b) => String(b.prediction_date).localeCompare(String(a.prediction_date))).slice(0, 100));
}

export function settlePredictions(rows, code, navDate, actualChange, settledAt = new Date().toISOString(), previousNavDate = '') {
  const normalized = normalizeAccuracyRows(rows);
  if (typeof navDate !== 'string' || !navDate || navDate === 'next' || !Number.isFinite(actualChange)) return normalized;
  return normalized.map(row => {
    const matches = row.target_nav_date === navDate || (row.target_nav_date === 'next'
      && row.base_nav_date && row.base_nav_date === previousNavDate);
    if (row.code !== code || Number.isFinite(row.actual_change) || !matches) return row;
    const measured = measuredAccuracy(row.predicted_change, actualChange);
    return measured ? { ...row, actual_change: actualChange, ...measured, settled_at: settledAt } : row;
  });
}

export function accuracyStats(rows) {
  // Old rows may contain errors computed from blank values. Keep the exported
  // history intact and measure only observations with both recorded numbers.
  const settled = normalizeAccuracyRows(rows)
    .map(row => measuredAccuracy(row.predicted_change, row.actual_change)).filter(Boolean);
  const abs = settled.map(row => Math.abs(row.error)).sort((a,b) => a-b);
  const mae = abs.length ? abs.reduce((a,b) => a+b,0) / abs.length : null;
  const bias = settled.length ? settled.reduce((sum,row) => sum + row.error,0) / settled.length : null;
  const direction = settled.length ? settled.filter(row => row.direction_correct).length / settled.length * 100 : null;
  const confidence = settled.length < 5 ? 'collecting' : settled.length < 20 ? 'low' : mae <= .5 && direction >= 70 ? 'high' : mae <= .8 ? 'medium' : 'low';
  return { samples: settled.length, mae, bias, directionRate: direction, p80: abs.length ? abs[Math.min(abs.length - 1, Math.ceil(abs.length * .8) - 1)] : null, confidence };
}

// Loaded only for an overseas fund or explicit export, never needed to paint
// the homepage. The refresh coordinator guards the call after dynamic import.
export function updateFundAccuracy(fund, { now = Date.now(), storage = defaultStorage() } = {}) {
  let rows = loadAccuracy(storage);
  const move = fund.latest_nav_move;
  const recordedAt = new Date(now).toISOString();
  if (move?.date && Number.isFinite(move.change)) {
    rows = settlePredictions(rows, fund.code, move.date, move.change, recordedAt, move.prevDate || '');
  }
  const china = new Date(now + 8 * 3600_000);
  const minute = china.getUTCHours() * 60 + china.getUTCMinutes();
  const independent = Object.hasOwn(fund, 'market_model_evidence');
  const quote = independent ? normalizeFundQuoteFreshness(fund, { now }) : fund.quote;
  const source = quote?.sourceTier === 'cache' ? quote.originalSource : quote?.sourceId;
  if (quote?.fundCode === fund.code && source === 'market-model'
      && quote?.valueKind === 'model_estimate' && quote.status === 'model' && fund.est_model && !fund.est_model_stale
      && quote.baseNavDate && quote.targetDate && Number.isFinite(quote.changePct) && minute >= 870) {
    rows = recordPrediction(rows, {
      code: fund.code, prediction_date: china.toISOString().slice(0, 10),
      target_nav_date: quote.targetDate, base_nav_date: quote.baseNavDate,
      model_version: quote.modelVersion ?? (independent ? 'unknown' : fund.est_model_version ?? 'unknown'),
      model_label: modelNoteForQuote(fund, quote, 'label'),
      predicted_change: quote.changePct, confidence: quote.confidence ?? (independent ? 'unknown' : fund.est_confidence ?? 'unknown'), recorded_at: recordedAt,
    });
  }
  saveAccuracy(rows, storage);
  fund.accuracy = accuracyStats(rows.filter(row => row.code === fund.code));
}
