import { describe, expect, it } from 'vitest'
import { fmtMs, fmtNumber, fmtPct, humanize, relTime, shortId } from '../lib/format'
import { tone } from '../lib/status'

describe('format helpers', () => {
  it('formats fractions as percentages', () => {
    expect(fmtPct(0.5)).toBe('50.0%')
    expect(fmtPct(0)).toBe('0.0%')
    expect(fmtPct(null)).toBe('—')
    expect(fmtPct(Number.NaN)).toBe('—')
  })
  it('scales durations', () => {
    expect(fmtMs(42.4)).toBe('42 ms')
    expect(fmtMs(1500)).toBe('1.5 s')
    expect(fmtMs(90_000)).toBe('1.5 min')
    expect(fmtMs(null)).toBe('—')
  })
  it('formats numbers and ids', () => {
    expect(fmtNumber(12345)).toBe('12,345')
    expect(fmtNumber(1.25, 1)).toBe('1.3')
    expect(shortId('44f3536e-aee1-441b')).toBe('44f3536e')
  })
  it('humanizes enum codes', () => {
    expect(humanize('DEAD_LETTER')).toBe('Dead letter')
    expect(humanize(undefined)).toBe('—')
  })
  it('describes relative time in both directions', () => {
    const now = Date.parse('2026-01-01T00:00:00Z')
    expect(relTime('2026-01-01T00:00:30Z', now)).toBe('in 30s')
    expect(relTime('2025-12-31T22:00:00Z', now)).toBe('2h ago')
  })
  it('maps every status to a label and falls back for unknown ones', () => {
    expect(tone('QUARANTINED').label).toBe('Quarantined')
    expect(tone('SOMETHING_NEW').label).toBe('SOMETHING_NEW')
  })
})
