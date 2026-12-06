// ABOUTME: Consumer side of GET /api/operations/summary (ADR 0042, issue 464): three sections with closed values.
// ABOUTME: A section the server could not read, or answered in a shape this build does not know, is `unavailable`.

export const LAST_RUN_STATES = ['OK', 'FAILED', 'STALE', 'NEVER_RAN', 'DISABLED'] as const;
export type LastRunState = (typeof LAST_RUN_STATES)[number];

export const PROVIDER_HEALTH_STATES = ['HEALTHY', 'DEGRADED', 'UNAVAILABLE', 'UNKNOWN'] as const;
export type ProviderHealthState = (typeof PROVIDER_HEALTH_STATES)[number];

export const MESSAGING_PROVIDER_KEYS = ['META_WHATSAPP'] as const;
export type MessagingProviderKey = (typeof MESSAGING_PROVIDER_KEYS)[number];

/** `capped` means more rows matched than the server counts; `count` is then the cap itself. */
export interface CappedCount {
  readonly count: number;
  readonly capped: boolean;
}

export interface Backlog {
  readonly pending: CappedCount;
  readonly due: CappedCount;
  readonly claimed: CappedCount;
  readonly expiredClaims: CappedCount;
  readonly retry: CappedCount;
  readonly exhausted: CappedCount;
  /** Whole seconds the oldest due item has waited; null when nothing is due. */
  readonly oldestDueAgeSeconds: number | null;
}

export interface LastRun {
  readonly state: LastRunState;
}

export interface ProviderHealth {
  readonly provider: MessagingProviderKey;
  readonly state: ProviderHealthState;
  /** ISO-8601 instant in whole seconds. */
  readonly stateChangedAt: string;
}

/** Unknown is never shown as zero or healthy: a section is either read in full or unavailable. */
export type Section<T> = { readonly kind: 'available'; readonly value: T } | { readonly kind: 'unavailable' };

export interface OperationsSummary {
  readonly backlog: Section<Backlog>;
  readonly lastRun: Section<LastRun>;
  readonly providerHealth: Section<ProviderHealth>;
}
