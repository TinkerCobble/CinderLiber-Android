import test from 'node:test';
import assert from 'node:assert/strict';
import { countVisit } from '../app/src/main/assets/reading-stats.js';

const day = '2026-12-26';
const visit = (state, page, total = 400, date = day, unit = 'estimate') =>
  countVisit(state, { page, total, unit }, date);

test('slow auto-scroll on adjacent pages credits each once and stays bounded', () => {
  for (const unit of ['estimate', 'page']) {
    let state = visit(undefined, 1, 400, day, unit);
    state = visit(state, 2, 400, day, unit);
    assert.equal(state.seen, '3');
    for (let i = 0; i < 10000; ++i) {
      assert.equal(visit(state, 2, 400, day, unit), state);
    }
    assert.equal(state.pages, 2);
    assert.equal(state.days, 1);
  }
});

test('backtracking changes only the target digit, preserving later pages', () => {
  let state;
  for (const page of [10, 1, 2, 3, 4, 9, 5, 10, 5, 1]) state = visit(state, page);
  assert.equal(state.seen, 'f13');
  assert.equal(state.pages, 7);
  const next = visit(state, 2, 400, '2026-12-27');
  assert.equal(next.seen, '2');
  assert.equal(next.pages, 8);
  assert.equal(next.days, 2);
  assert.equal(next.since, day);
});

test('existing oversized daily data is bounded even on a previously counted page', () => {
  const old = { ...visit(undefined, 1), seen: '1'.repeat(24000) };
  const state = visit(old, 1);
  assert.equal(state.seen.length, 100);
  assert.equal(state.pages, old.pages);
  assert.equal(state.days, old.days);
  assert.equal(visit(state, 2).pages, 2);
  assert.equal(visit(state, 2).seen.length, 100);
});

test('maximum book size, out-of-order pages and rejected positions', () => {
  let state = visit(undefined, 64000, 64000);
  for (const page of [1, 63800, 2, 3, 4, 64000, 2]) {
    state = visit(state, page, 64000);
    assert.equal(state.seen.length, 16000);
  }
  assert.equal(state.pages, 6);
  assert.ok(JSON.stringify(state).length < 32000);
  for (const page of [0, 64001, NaN, 1.5]) assert.equal(visit(state, page, 64000), state);
  assert.equal(visit(state, 1, 64001), state);
});
