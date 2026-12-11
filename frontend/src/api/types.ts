export type Role = 'ADMIN' | 'OPERATOR' | 'VIEWER'
export type EventStatus = 'RECEIVED' | 'PENDING' | 'PROCESSING' | 'RETRY_SCHEDULED' | 'PROCESSED' | 'FAILED' | 'DEAD_LETTER' | 'QUARANTINED'

export interface Page<T> { items: T[]; page: number; size: number; totalItems: number; totalPages: number }

export interface EventSummary {
  eventId: string; tenantId: string; eventType: string; status: EventStatus; destination: string; priority: number
  retryCount: number; maxRetries: number; attemptCount: number; replayCount: number
  failureCategory: string | null; failureCode: string | null; lastError: string | null; source: string
  createdAt: string; updatedAt: string; processedAt: string | null; nextRetryAt: string | null
  lastReplayedAt?: string | null; lastReplayedBy?: string | null
}
export interface Attempt {
  attemptNumber: number; attemptType: string; workerId: string; startedAt: string; finishedAt: string | null
  durationMs: number | null; outcome: 'SUCCESS' | 'FAILURE' | 'LEASE_EXPIRED'; failureCategory: string | null
  failureCode: string | null; errorMessage: string | null; classificationReason: string | null; recoveryDecision: string | null
}
export interface RecoveryAction {
  id: number; playbookCode: string | null; actionType: string; mode: string; status: string; scopeKey: string | null
  destination: string | null; parameters: Record<string, unknown>; reason: string; result: string | null
  affectedCount: number; triggeredBy: string; createdAt: string; executedAt: string | null; incidentId: number | null
}
export interface EventDetail {
  event: EventSummary; payload: unknown; idempotencyKey: string | null; payloadHash: string
  processingStartedAt: string | null; lockedBy: string | null; leaseExpiresAt: string | null
  attempts: Attempt[]; recoveryActions: RecoveryAction[]
}
export interface Worker { id: string; state: string; lastHeartbeat: string | null; processed: number; failed: number; currentEventId: string | null; healthy: boolean }
export interface Circuit {
  destination: string; state: 'CLOSED' | 'OPEN' | 'HALF_OPEN'; consecutiveFailures: number; halfOpenSuccesses: number
  halfOpenInFlight: number; openedAt: string | null; lastFailureAt: string | null; lastTransitionAt: string
  lastTransitionReason: string | null; openCount: number; retryAt: string | null; failureThreshold: number
  openDurationSeconds: number; waitingEvents: number
  windowSize: number; minimumCalls: number; failureRateThresholdPercent: number
  windowCalls: number; windowFailures: number; failureRatePercent: number
}
export interface Overview {
  generatedAt: string; total: number; byStatus: Record<string, number>; processed: number; failed: number; pending: number
  processing: number; retryScheduled: number; deadLetter: number; quarantined: number; successRate: number | null
  recoverySuccessRate: number | null; avgLatencyMs: number | null; p95LatencyMs: number | null; retriesLastHour: number
  attemptsLastHour: number; eventsPerMinute: number; openIncidents: number; pendingApprovals: number
  workers: Worker[]; circuits: Circuit[]
}
export interface TimeBucket { bucket: string; ingested: number; processed: number; failedAttempts: number; retries: number }
export interface BreakdownRow { key: string; total: number; processed: number; failed: number; deadLetter: number; quarantined: number; pending: number; avgLatencyMs: number | null }
export interface Breakdown {
  hours: number; byEventType: BreakdownRow[]; byDestination: BreakdownRow[]
  failureCodes: { code: string; category: string; count: number }[]
  attemptsByType: { attemptType: string; total: number; success: number; failure: number }[]
  latencyPercentilesMs: Record<string, number | null>
}
export interface Incident {
  id: number; title: string; status: 'OPEN' | 'ACKNOWLEDGED' | 'RESOLVED'; severity: 'LOW' | 'MEDIUM' | 'HIGH' | 'CRITICAL'
  destination: string | null; eventType: string | null; failureCode: string | null; summary: string; occurrences: number
  firstSeenAt: string; lastSeenAt: string; acknowledgedBy: string | null; resolvedAt: string | null; resolutionNote: string | null
}
export interface Playbook {
  code: string; name: string; description: string; triggerCondition: string; failureCategory: string | null
  eligibilityRule: string; action: string; mode: 'AUTOMATIC' | 'APPROVAL'; maxExecutions: number
  executionWindowSeconds: number; cooldownSeconds: number; permissionLevel: string; enabled: boolean
  updatedAt: string; executionsInWindow: number
}
export interface Approval {
  id: number; requestedBy: string; requestedAt: string; expiresAt: string; decision: 'PENDING' | 'APPROVED' | 'REJECTED' | 'EXPIRED'
  decidedBy: string | null; decidedAt: string | null; comment: string | null; action: RecoveryAction
}
export interface OperationResult { message: string; recoveryActionId: number | null; approvalId: number | null; affectedCount: number }
export interface FailurePattern {
  fingerprint: string; destination: string; failureCode: string; category: string; normalizedMessage: string
  sampleMessage: string; occurrences: number; affectedEvents: number; eventTypes: string[]; firstSeen: string
  lastSeen: string; recentPerMinute: number; baselinePerMinute: number; trend: string
  outcomes: { recovered: number; stillRetrying: number; deadLettered: number; quarantined: number; failed: number }
}
export interface Recommendation {
  id: string; title: string; playbookCode: string; rationale: string; priority: 'HIGH' | 'MEDIUM' | 'LOW' | 'INFO'
  requiresApproval: boolean; suggestedAction: string; actionParameters: Record<string, string>; patternFingerprint: string
}
export interface Analysis {
  generatedAt: string; windowMinutes: number; narrative: string; narrativeSource: string
  facts: { statement: string; evidence: Record<string, unknown> }[]; patterns: FailurePattern[]
  anomalies: { kind: string; subject: string; description: string; recentRate: number; baselineRate: number }[]
  suspectedCauses: { statement: string; supportingEvidence: string[]; confidence: string }[]
  recommendations: Recommendation[]; disclaimer: string
}
export interface IncidentBriefing {
  incidentId: number; title: string; narrative: string; facts: Analysis['facts']
  suspectedCauses: Analysis['suspectedCauses']; recommendations: Recommendation[]; pattern: FailurePattern | null
}
export interface ApiKey { id: number; name: string; keyPrefix: string; tenantId: string; createdBy: string | null; createdAt: string; lastUsedAt: string | null; revokedAt: string | null }
export interface EventType { code: string; description: string; destination: string; requiredFields: string[]; maxRetries: number; defaultPriority: number; enabled: boolean }
export interface Injection { destination: string; mode: string; failureRatePercent: number; expiresAt: string | null; remainingFailures: number | null; injectedFailures: number }
export interface SimulatorStatus { enabled: boolean; trafficEnabled: boolean; trafficEventsPerSecond: number; injections: Injection[]; destinations: string[]; deliveredByDestination: Record<string, number>; notice: string }
export interface AuditEntry { id: number; actor: string; action: string; entityType: string; entityId: string | null; details: Record<string, unknown>; createdAt: string }
export interface PipelineSignal { stage: string; eventId: string | null; eventType: string | null; destination: string | null; status: string | null; detail: string | null; at: string; data: Record<string, unknown> }
export type DestinationMode = 'SIMULATED' | 'WEBHOOK'
export interface Destination {
  code: string
  name: string
  mode: DestinationMode
  endpointUrl: string | null
  timeoutMs: number
  customHeaders: Record<string, string>
  enabled: boolean
  hasSecret: boolean
  secretPrefix: string | null
  hasPreviousSecret: boolean
  previousSecretExpiresAt: string | null
  createdAt: string
  updatedAt: string
  updatedBy: string | null
}
export interface DestinationSecretResponse {
  destination: Destination
  signingSecret: string | null
  warning: string | null
}
export interface RotateSecretResponse {
  destination: Destination
  signingSecret: string
  previousSecretExpiresAt: string | null
  warning: string | null
}
export interface WebhookTestResponse {
  destination: string
  reachable: boolean
  statusCode: number | null
  durationMs: number
  detail: string
}
export interface ApiError { status: number; code: string; message: string; details: string[] }
