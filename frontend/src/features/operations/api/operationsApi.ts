// ABOUTME: Reads the active workspace's operations summary through the shared tenant-scoped HTTP client.
// ABOUTME: Narrows each section on its own at runtime and keeps only the members the contract names.
import { httpClient } from '@/shared/api/httpClient';
import {
  LAST_RUN_STATES,
  MESSAGING_PROVIDER_KEYS,
  PROVIDER_HEALTH_STATES,
  type Backlog,
  type CappedCount,
  type LastRun,
  type OperationsSummary,
  type ProviderHealth,
  type Section
} from '../types';

export const OPERATIONS_SUMMARY_PATH = '/api/operations/summary';

export class InvalidOperationsResponseError extends Error {
  constructor() {
    super('La respuesta del servidor sobre la operación no tiene el formato esperado.');
    this.name = 'InvalidOperationsResponseError';
  }
}

const UNAVAILABLE = { kind: 'unavailable' } as const;
const INSTANT_IN_SECONDS = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$/;

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function isOneOf<T extends string>(allowed: readonly T[], value: unknown): value is T {
  return typeof value === 'string' && (allowed as readonly string[]).includes(value);
}

function isCount(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0;
}

function cappedCount(value: unknown): CappedCount | null {
  if (!isRecord(value) || !isCount(value.count) || typeof value.capped !== 'boolean') return null;
  return { count: value.count, capped: value.capped };
}

function backlog(section: Record<string, unknown>): Backlog | null {
  const pending = cappedCount(section.pending);
  const due = cappedCount(section.due);
  const claimed = cappedCount(section.claimed);
  const expiredClaims = cappedCount(section.expiredClaims);
  const retry = cappedCount(section.retry);
  const exhausted = cappedCount(section.exhausted);
  const age = section.oldestDueAgeSeconds;
  if (!pending || !due || !claimed || !expiredClaims || !retry || !exhausted) return null;
  if (age !== null && !isCount(age)) return null;
  return { pending, due, claimed, expiredClaims, retry, exhausted, oldestDueAgeSeconds: age };
}

function lastRun(section: Record<string, unknown>): LastRun | null {
  return isOneOf(LAST_RUN_STATES, section.state) ? { state: section.state } : null;
}

function providerHealth(section: Record<string, unknown>): ProviderHealth | null {
  const { provider, state, stateChangedAt } = section;
  if (
    !isOneOf(MESSAGING_PROVIDER_KEYS, provider) ||
    !isOneOf(PROVIDER_HEALTH_STATES, state) ||
    typeof stateChangedAt !== 'string' ||
    !INSTANT_IN_SECONDS.test(stateChangedAt) ||
    Number.isNaN(Date.parse(stateChangedAt))
  ) {
    return null;
  }
  return { provider, state, stateChangedAt };
}

// A section in a shape this build does not know (a new state, a missing member) reads as unavailable, never as a
// default value: the other sections still render.
function section<T>(value: unknown, narrow: (section: Record<string, unknown>) => T | null): Section<T> {
  if (!isRecord(value) || value.availability !== 'AVAILABLE') return UNAVAILABLE;
  const narrowed = narrow(value);
  return narrowed === null ? UNAVAILABLE : { kind: 'available', value: narrowed };
}

export function narrowSummary(body: unknown): OperationsSummary {
  if (!isRecord(body)) throw new InvalidOperationsResponseError();
  return {
    backlog: section(body.backlog, backlog),
    lastRun: section(body.lastRun, lastRun),
    providerHealth: section(body.providerHealth, providerHealth)
  };
}

export const operationsApi = {
  async getSummary(signal: AbortSignal): Promise<OperationsSummary> {
    const response = await httpClient.request<unknown>(OPERATIONS_SUMMARY_PATH, { signal });
    return narrowSummary(response.data);
  }
};
