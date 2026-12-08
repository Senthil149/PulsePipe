import type { ReactNode } from 'react'

/** Chart tokens. Series colours were validated for the dark panel surface; status colours stay reserved. */
export const series = { s1: '#4C8DFF', s2: '#e76624', s3: '#00a888' } as const
export const chartInk = { axis: '#5B6885', grid: '#1c2843', text: '#8A97B3', surface: '#111A2E' }

export const axisProps = {
  stroke: chartInk.axis,
  tick: { fill: chartInk.text, fontSize: 12 },
  tickLine: false,
  axisLine: { stroke: chartInk.grid },
} as const

export function Legend({ items }: { items: { color: string; label: string; dashed?: boolean }[] }) {
  return (
    <ul className="flex flex-wrap items-center gap-x-4 gap-y-1 text-[12.5px] text-muted">
      {items.map((i) => (
        <li key={i.label} className="inline-flex items-center gap-1.5">
          <span className="inline-block h-[3px] w-4 rounded-full" style={{ background: i.color }} aria-hidden />
          {i.label}
        </li>
      ))}
    </ul>
  )
}

interface TipPayload { name?: string | number; value?: number | string; color?: string; dataKey?: string | number }
/** Tooltip body for Recharts: text in text inks, colour only on the key swatch. */
export function ChartTooltip({ active, payload, label, labelFormat, valueFormat }: {
  active?: boolean; payload?: TipPayload[]; label?: string | number
  labelFormat?: (l: string | number) => ReactNode; valueFormat?: (v: number) => string
}) {
  if (!active || !payload?.length) return null
  return (
    <div className="glass rounded-xl border border-hairline px-3 py-2 text-[12.5px] shadow-xl">
      {label !== undefined && <div className="mb-1 text-faint">{labelFormat ? labelFormat(label) : label}</div>}
      <ul className="space-y-0.5">
        {payload.map((p) => (
          <li key={String(p.dataKey ?? p.name)} className="flex items-center justify-between gap-6">
            <span className="inline-flex items-center gap-1.5 text-muted">
              <span className="h-2 w-2 rounded-full" style={{ background: p.color }} aria-hidden />{p.name}
            </span>
            <span className="tabular text-ink">{typeof p.value === 'number' ? (valueFormat ? valueFormat(p.value) : p.value.toLocaleString()) : p.value}</span>
          </li>
        ))}
      </ul>
    </div>
  )
}

/** Visually hidden data table so every chart has a non-visual reading. */
export function SrTable({ caption, columns, rows }: { caption: string; columns: string[]; rows: (string | number)[][] }) {
  return (
    <table className="sr-only">
      <caption>{caption}</caption>
      <thead><tr>{columns.map((c) => <th key={c}>{c}</th>)}</tr></thead>
      <tbody>{rows.map((r, i) => <tr key={i}>{r.map((v, j) => <td key={j}>{v}</td>)}</tr>)}</tbody>
    </table>
  )
}
