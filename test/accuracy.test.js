import test from 'node:test';
import assert from 'node:assert/strict';
import {
  accuracyStats,
  loadAccuracy,
  normalizeAccuracyRows,
  recordPrediction,
  saveAccuracy,
  settlePredictions,
  updateFundAccuracy,
} from '../js/accuracy.js';

test('records once, settles and computes traceable accuracy', () => {
  let rows = recordPrediction([], { code: '012920', prediction_date: '2026-07-10', target_nav_date: '2026-07-10', model_version: '1', predicted_change: -1 });
  rows = recordPrediction(rows, { code: '012920', prediction_date: '2026-07-10', target_nav_date: '2026-07-10', model_version: '1', predicted_change: -1 });
  assert.equal(rows.length, 1);
  rows = settlePredictions(rows, '012920', '2026-07-10', -0.8);
  assert.equal(accuracyStats(rows).mae, 0.19999999999999996);
  assert.equal(accuracyStats(rows).directionRate, 100);
});

test('the accuracy ledger binds the selected model period and never records a stale quote', () => {
  let raw = null;
  const storage = { getItem: () => raw, setItem: (_key, value) => { raw = value; } };
  const fund = { code: '012920', est_model: true, est_model_stale: false, est_change: 99,
    nav_date: '2026-09-01', est_model_version: 'test', quote: {
      fundCode: '012920', sourceId: 'market-model', sourceTier: 'model',
      valueKind: 'model_estimate', status: 'model', changePct: 1.5,
      baseNavDate: '2026-09-21', targetDate: '2026-09-22',
    } };
  updateFundAccuracy(fund, { now: Date.parse('2026-09-22T14:45:00+08:00'), storage });
  const [prediction] = JSON.parse(raw);
  assert.equal(prediction.predicted_change, 1.5);
  assert.equal(prediction.base_nav_date, '2026-09-21');
  assert.equal(prediction.target_nav_date, '2026-09-22');
  raw = null;
  updateFundAccuracy({ ...fund, quote: { ...fund.quote, status: 'stale' } }, { now: Date.parse('2026-09-23T14:45:00+08:00'), storage });
  assert.deepEqual(JSON.parse(raw), []);
});

test('settles next-NAV predictions only against their recorded base NAV date', () => {
  const rows = [
    { code: '012920', prediction_date: '2026-07-28', target_nav_date: 'next', base_nav_date: '2026-07-24', predicted_change: 1, actual_change: null },
    { code: '012920', prediction_date: '2026-07-29', target_nav_date: 'next', base_nav_date: '2026-07-28', predicted_change: -1, actual_change: null },
  ];
  const settled = settlePredictions(rows, '012920', '2026-07-29', -0.8, '2026-07-30T00:00:00.000Z', '2026-07-28');
  assert.equal(settled[0].actual_change, null);
  assert.equal(settled[1].actual_change, -0.8);
});

test('degrades malformed accuracy storage and non-array inputs without throwing', () => {
  const invalidStorage = {
    getItem() { return JSON.stringify({ unexpected: true }); },
    setItem() { throw new Error('quota'); },
  };

  assert.deepEqual(loadAccuracy(invalidStorage), []);
  assert.equal(saveAccuracy({ unexpected: true }, invalidStorage), false);
  assert.deepEqual(loadAccuracy({ getItem() { throw new Error('storage blocked'); } }), []);
  assert.deepEqual(normalizeAccuracyRows({ unexpected: true }), []);
  assert.deepEqual(recordPrediction({ unexpected: true }, { code: '012920' }), [{
    code: '012920', actual_change: null, error: null, direction_correct: null, settled_at: null,
  }]);
  assert.deepEqual(recordPrediction([], null), []);
  assert.deepEqual(settlePredictions({ unexpected: true }, '012920', '2026-07-10', 1), []);
  assert.equal(accuracyStats({ unexpected: true }).samples, 0);
});

const observation = {
  code: '012920', prediction_date: '2026-07-10', target_nav_date: '2026-07-10', model_version: '1',
  predicted_change: 0, actual_change: null, error: null, direction_correct: null, settled_at: null,
};

test('accuracy does not turn missing, string or non-finite observations into zero', () => {
  const invalid = [null, undefined, '', '0', NaN, Infinity];
  const rows = invalid.map(predicted_change => ({ ...observation, predicted_change }));
  assert.deepEqual(settlePredictions(rows, observation.code, observation.target_nav_date, 1.25), rows);
  for (const missing of invalid) {
    assert.deepEqual(settlePredictions([observation], observation.code, observation.target_nav_date, missing),
      [observation]);
  }
  const contaminated = [
    { ...observation, predicted_change: null, actual_change: 1.25, error: -1.25, direction_correct: false },
    { ...observation, actual_change: '0', error: 0, direction_correct: true },
    { ...observation, actual_change: null, error: 0, direction_correct: true },
  ];
  assert.equal(accuracyStats(contaminated).samples, 0);
  const settled = settlePredictions([observation], observation.code, observation.target_nav_date, 0);
  assert.deepEqual(accuracyStats([...contaminated, ...settled]), {
    samples: 1, mae: 0, bias: 0, directionRate: 100, p80: 0, confidence: 'collecting',
  });
});

test('first finite prediction can replace an incomplete same-key row without changing a genuine observation', () => {
  const archived = { ...observation, prediction_date: '2026-07-08', actual_change: 2, error: -2,
    direction_correct: false, settled_at: '2026-07-09T15:00:00Z' };
  const otherModel = { ...observation, model_version: '2', predicted_change: null };
  const blank = { ...observation, predicted_change: null };
  const first = { ...observation, recorded_at: '2026-07-10T06:30:00Z' };
  const recorded = recordPrediction([archived, otherModel, blank], first);
  assert.equal(recorded.length, 3);
  assert.deepEqual(recorded.find(row => row.model_version === '1' && row.prediction_date === first.prediction_date), first);
  assert.ok(recorded.includes(archived));
  assert.ok(recorded.includes(otherModel));
  assert.deepEqual(recordPrediction(recorded, { ...first, predicted_change: 2, recorded_at: 'later' }), recorded);
  const formerlySettled = { ...blank, actual_change: 0.5, error: -0.5, settled_at: 'immutable' };
  assert.deepEqual(recordPrediction([formerlySettled], first), [formerlySettled]);
});

test('only the correct official NAV can repair a malformed actual and existing observations are not rewritten', () => {
  const invalidActual = { ...observation, target_nav_date: 'next', base_nav_date: '2026-07-09',
    actual_change: '0.5', error: -0.5, settled_at: '2026-07-10T01:00:00Z' };
  const published = { ...observation, actual_change: 0, error: 0, direction_correct: true,
    settled_at: '2026-07-10T01:00:00Z' };
  const rows = [invalidActual, published];
  const recordedAt = '2026-07-10T02:00:00Z';
  assert.deepEqual(settlePredictions(rows, observation.code, '2026-07-11', 1, recordedAt, '2026-07-10'), rows);
  const [fixed, unchanged] = settlePredictions(rows, observation.code, '2026-07-10', 1, recordedAt, '2026-07-09');
  assert.equal(fixed.actual_change, 1);
  assert.equal(fixed.error, -1);
  assert.equal(fixed.settled_at, recordedAt);
  assert.equal(unchanged, published);
  assert.equal(accuracyStats([{ ...published, error: -7, direction_correct: false }]).mae, 0);
  assert.equal(accuracyStats([{ ...published, error: -7, direction_correct: false }]).directionRate, 100);
});

test('repairing an incomplete prediction does not cross NAV periods', () => {
  const prior = { ...observation, predicted_change: null, base_nav_date: '2026-07-09' };
  const valid = { ...prior, predicted_change: 0 };
  for (const otherPeriod of [
    { ...valid, target_nav_date: 'next' },
    { ...valid, target_nav_date: '2026-07-13' },
    { ...valid, base_nav_date: '2026-07-08' },
  ]) {
    assert.deepEqual(recordPrediction([prior], otherPeriod), [prior]);
  }
  assert.deepEqual(recordPrediction([prior], valid), [valid]);
});
