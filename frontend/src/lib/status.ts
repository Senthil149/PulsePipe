/** One meaning per colour, used everywhere: good=ok, waiting=signal, retry=warn, bad=bad, quarantine=violet-ish. */
export const statusTone: Record<string, { fg: string; bg: string; dot: string; label: string }> = {
  RECEIVED: { fg: 'text-muted', bg: 'bg-hairline/40', dot: 'bg-muted', label: 'Received' },
  PENDING: { fg: 'text-signal', bg: 'bg-signal/12', dot: 'bg-signal', label: 'Queued' },
  PROCESSING: { fg: 'text-cyan', bg: 'bg-cyan/12', dot: 'bg-cyan', label: 'Processing' },
  RETRY_SCHEDULED: { fg: 'text-warn', bg: 'bg-warn/12', dot: 'bg-warn', label: 'Retry scheduled' },
  PROCESSED: { fg: 'text-ok', bg: 'bg-ok/12', dot: 'bg-ok', label: 'Processed' },
  FAILED: { fg: 'text-bad', bg: 'bg-bad/12', dot: 'bg-bad', label: 'Failed' },
  DEAD_LETTER: { fg: 'text-bad', bg: 'bg-bad/12', dot: 'bg-bad', label: 'Dead letter' },
  QUARANTINED: { fg: 'text-quarantine', bg: 'bg-quarantine/12', dot: 'bg-quarantine', label: 'Quarantined' },
  CLOSED: { fg: 'text-ok', bg: 'bg-ok/12', dot: 'bg-ok', label: 'Closed' },
  OPEN: { fg: 'text-bad', bg: 'bg-bad/12', dot: 'bg-bad', label: 'Open' },
  HALF_OPEN: { fg: 'text-warn', bg: 'bg-warn/12', dot: 'bg-warn', label: 'Half-open' },
  SUCCESS: { fg: 'text-ok', bg: 'bg-ok/12', dot: 'bg-ok', label: 'Success' },
  FAILURE: { fg: 'text-bad', bg: 'bg-bad/12', dot: 'bg-bad', label: 'Failure' },
  LEASE_EXPIRED: { fg: 'text-warn', bg: 'bg-warn/12', dot: 'bg-warn', label: 'Lease expired' },
  COMPLETED: { fg: 'text-ok', bg: 'bg-ok/12', dot: 'bg-ok', label: 'Completed' },
  SKIPPED: { fg: 'text-muted', bg: 'bg-hairline/40', dot: 'bg-muted', label: 'Skipped' },
  PENDING_APPROVAL: { fg: 'text-violet', bg: 'bg-violet/14', dot: 'bg-violet', label: 'Awaiting approval' },
  APPROVED: { fg: 'text-ok', bg: 'bg-ok/12', dot: 'bg-ok', label: 'Approved' },
  REJECTED: { fg: 'text-bad', bg: 'bg-bad/12', dot: 'bg-bad', label: 'Rejected' },
  EXPIRED: { fg: 'text-muted', bg: 'bg-hairline/40', dot: 'bg-muted', label: 'Expired' },
  EXECUTING: { fg: 'text-cyan', bg: 'bg-cyan/12', dot: 'bg-cyan', label: 'Executing' },
  ACKNOWLEDGED: { fg: 'text-warn', bg: 'bg-warn/12', dot: 'bg-warn', label: 'Acknowledged' },
  RESOLVED: { fg: 'text-ok', bg: 'bg-ok/12', dot: 'bg-ok', label: 'Resolved' },
  LOW: { fg: 'text-muted', bg: 'bg-hairline/40', dot: 'bg-muted', label: 'Low' },
  MEDIUM: { fg: 'text-warn', bg: 'bg-warn/12', dot: 'bg-warn', label: 'Medium' },
  HIGH: { fg: 'text-bad', bg: 'bg-bad/12', dot: 'bg-bad', label: 'High' },
  CRITICAL: { fg: 'text-bad', bg: 'bg-bad/20', dot: 'bg-bad', label: 'Critical' },
  INFO: { fg: 'text-muted', bg: 'bg-hairline/40', dot: 'bg-muted', label: 'Info' },
  WEBHOOK: { fg: 'text-cyan', bg: 'bg-cyan/12', dot: 'bg-cyan', label: 'Webhook' },
  SIMULATED: { fg: 'text-violet', bg: 'bg-violet/14', dot: 'bg-violet', label: 'Simulated' },
}

export function tone(key: string | null | undefined) {
  return statusTone[key ?? ''] ?? { fg: 'text-muted', bg: 'bg-hairline/40', dot: 'bg-muted', label: key ?? '—' }
}
