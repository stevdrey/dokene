// ABOUTME: Consumer side of the operations summary v1 fixtures: every example narrows to the typed summary, the closed
// ABOUTME: value lists match, and a malformed section reads as unavailable without hiding the others or leaking members.
import summaryJson from '../../../../../backend/src/test/resources/contracts/operations/v1/summary.json?raw';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { httpClient } from '@/shared/api/httpClient';
import {
  InvalidOperationsResponseError,
  OPERATIONS_SUMMARY_PATH,
  narrowSummary,
  operationsApi
} from '../api/operationsApi';
import { LAST_RUN_STATES, MESSAGING_PROVIDER_KEYS, PROVIDER_HEALTH_STATES } from '../types';

const fixture = JSON.parse(summaryJson);
const valid: Record<string, Record<string, Record<string, unknown>>> = fixture.response.valid;
const healthy = valid.healthyWithBacklog;

function withSection(name: string, patch: Record<string, unknown>) {
  return { ...healthy, [name]: { ...healthy[name], ...patch } };
}

afterEach(() => {
  vi.restoreAllMocks();
  httpClient.setTenantId(null);
});

describe('operations summary contract', () => {
  it('uses the same closed value lists as the backend', () => {
    expect(fixture.enums.LastRunState).toEqual([...LAST_RUN_STATES]);
    expect(fixture.enums.ProviderHealthState).toEqual([...PROVIDER_HEALTH_STATES]);
    expect(fixture.enums.MessagingProviderKey).toEqual([...MESSAGING_PROVIDER_KEYS]);
    expect(fixture.enums.Availability).toEqual(['AVAILABLE', 'UNAVAILABLE']);
  });

  it.each(Object.entries(valid))('narrows %s section by section', (_name, body) => {
    const summary = narrowSummary(body);
    for (const name of ['backlog', 'lastRun', 'providerHealth'] as const) {
      const section = body[name];
      if (section.availability === 'UNAVAILABLE') {
        expect(summary[name]).toEqual({ kind: 'unavailable' });
      } else {
        const { availability: _availability, ...members } = section;
        expect(summary[name]).toEqual({ kind: 'available', value: members });
      }
    }
  });

  it('keeps only the members the contract names', () => {
    const summary = narrowSummary({
      ...withSection('providerHealth', { lastSignalAt: '2026-11-30T15:00:00Z', tenantId: 'leak' }),
      tenantId: 'leak'
    });
    expect(summary.providerHealth).toEqual({
      kind: 'available',
      value: { provider: 'META_WHATSAPP', state: 'HEALTHY', stateChangedAt: '2026-11-30T14:02:11Z' }
    });
    expect(JSON.stringify(summary)).not.toContain('leak');
  });

  it.each([
    ['an unknown last run state', 'lastRun', { state: 'PAUSED' }],
    ['a missing last run state', 'lastRun', { state: undefined }],
    ['an unknown provider state', 'providerHealth', { state: 'MAYBE' }],
    ['an unknown provider', 'providerHealth', { provider: 'OTHER' }],
    ['a provider time that is not an instant', 'providerHealth', { stateChangedAt: 'yesterday' }],
    ['a negative count', 'backlog', { due: { count: -1, capped: false } }],
    ['a fractional count', 'backlog', { retry: { count: 1.5, capped: false } }],
    ['a count without its capped flag', 'backlog', { exhausted: { count: 1 } }],
    ['a missing count', 'backlog', { claimed: undefined }],
    ['a textual age', 'backlog', { oldestDueAgeSeconds: '30' }],
    ['an unknown availability', 'backlog', { availability: 'PARTIAL' }]
  ])('reads %s as an unavailable section and keeps the others', (_label, name, patch) => {
    const summary = narrowSummary(withSection(name, patch));
    expect(summary[name as 'backlog' | 'lastRun' | 'providerHealth']).toEqual({ kind: 'unavailable' });
    const others = (['backlog', 'lastRun', 'providerHealth'] as const).filter((other) => other !== name);
    for (const other of others) {
      expect(summary[other].kind).toBe('available');
    }
  });

  it('reads a missing section as unavailable', () => {
    const { lastRun: _lastRun, ...rest } = healthy;
    expect(narrowSummary(rest).lastRun).toEqual({ kind: 'unavailable' });
  });

  it.each([null, [], 'summary', 42])('rejects a body that is not an object: %j', (body) => {
    expect(() => narrowSummary(body)).toThrow(InvalidOperationsResponseError);
  });
});

describe('operationsApi.getSummary', () => {
  it('reads the summary of the active workspace with the session cookie', async () => {
    httpClient.setTenantId('tenant-a');
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      new Response(JSON.stringify(healthy), { status: 200, headers: { 'Content-Type': 'application/json' } })
    );
    const summary = await operationsApi.getSummary(new AbortController().signal);

    expect(summary.lastRun).toEqual({ kind: 'available', value: { state: 'OK' } });
    expect(fetchSpy).toHaveBeenCalledTimes(1);
    const [url, init] = fetchSpy.mock.calls[0];
    expect(url).toBe(OPERATIONS_SUMMARY_PATH);
    expect(init?.method).toBe('GET');
    expect(init?.credentials).toBe('include');
    expect(init?.body).toBeUndefined();
    expect((init?.headers as Record<string, string>)['X-Tenant-Id']).toBe('tenant-a');
    expect((init?.headers as Record<string, string>)['X-CSRF-TOKEN']).toBeUndefined();
  });

  it('fails on a 200 that carries no JSON summary', async () => {
    httpClient.setTenantId('tenant-a');
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(new Response('<html></html>', { status: 200 }));
    await expect(operationsApi.getSummary(new AbortController().signal)).rejects.toBeInstanceOf(
      InvalidOperationsResponseError
    );
  });
});
