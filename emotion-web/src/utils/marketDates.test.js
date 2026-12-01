import test from 'node:test'
import assert from 'node:assert/strict'
import { marketToday, shiftDate } from './marketDates.js'

test('market day changes at midnight in Shanghai', () => {
  assert.equal(marketToday(new Date('2026-11-30T15:59:59Z')), '2026-11-30')
  assert.equal(marketToday(new Date('2026-11-30T16:00:00Z')), '2026-12-01')
})

test('shifts the date without applying the local time offset', () => {
  assert.equal(shiftDate('2026-12-01', -30), '2026-11-01')
  assert.equal(shiftDate('2026-01-01', -1), '2025-12-31')
  assert.equal(shiftDate('2028-03-01', -1), '2028-02-29')
})
