// ABOUTME: Holds the operations summary of one workspace: first load, manual refresh, failures and the session end.
// ABOUTME: Aborts on unmount (the panel remounts per tenant), drops late replies, and never polls on its own.
import { useCallback, useEffect, useRef, useState } from 'react';
import {
  AbortedTenantRequestError,
  ApiError,
  StaleSessionError,
  getFriendlyErrorMessage
} from '@/shared/api/httpClient';
import { operationsApi } from '../api/operationsApi';
import { runAtDeadline } from '../utils/deadlineTimer';
import type { OperationsSummary } from '../types';

export type Failure =
  | { readonly kind: 'forbidden' }
  | { readonly kind: 'rateLimited'; readonly retryAfterSeconds: number | null }
  | { readonly kind: 'failed'; readonly message: string };

export type SummaryState =
  | { readonly kind: 'loading' }
  | {
      readonly kind: 'ready';
      readonly summary: OperationsSummary;
      readonly fetchedAt: Date;
      /** Successful reads since mount; more than one means a refresh landed. */
      readonly reads: number;
      readonly refreshing: boolean;
      /** The latest refresh failed; the summary shown is the previous one. */
      readonly refreshFailure: Failure | null;
    }
  | { readonly kind: 'failed'; readonly failure: Failure }
  | { readonly kind: 'sessionEnded' };

export interface OperationsSummaryHandle {
  readonly state: SummaryState;
  readonly refresh: () => void;
  /** True until the Retry-After of the latest 429 has passed; refresh does nothing meanwhile. */
  readonly coolingDown: boolean;
}

const GENERIC_FAILURE = 'No se pudo obtener el estado de la operación. Intenta de nuevo en unos momentos.';

function isAbort(error: unknown): boolean {
  return (error instanceof Error && error.name === 'AbortError') || error instanceof AbortedTenantRequestError;
}

function endsSession(error: unknown): boolean {
  return (error instanceof ApiError && error.status === 401) || error instanceof StaleSessionError;
}

function toFailure(error: unknown): Failure {
  if (error instanceof ApiError && error.status === 403) return { kind: 'forbidden' };
  if (error instanceof ApiError && error.status === 429) {
    return { kind: 'rateLimited', retryAfterSeconds: error.retryAfterSeconds ?? null };
  }
  // Mapped by status only: text from an error body (a proxy, a future backend change) never reaches the UI. Any other
  // failure (a malformed body, the network) gets a generic message rather than an internal detail.
  return {
    kind: 'failed',
    message: error instanceof ApiError ? getFriendlyErrorMessage(error.status, 'GET') : GENERIC_FAILURE
  };
}

export function useOperationsSummary(): OperationsSummaryHandle {
  const [state, setState] = useState<SummaryState>({ kind: 'loading' });
  const controllerRef = useRef<AbortController | null>(null);
  const seq = useRef(0);
  const sessionEnded = useRef(false);
  const [coolingDown, setCoolingDown] = useState(false);
  const coolingDownRef = useRef(false);
  const cancelCooldown = useRef<(() => void) | null>(null);
  // A request is in flight: a second activation (a repeated click or key press) starts nothing.
  const inFlight = useRef(false);

  // Ends only when the full Retry-After has passed, however long: the wait is scheduled in bounded chunks.
  const startCooldown = useCallback((seconds: number) => {
    cancelCooldown.current?.();
    coolingDownRef.current = true;
    setCoolingDown(true);
    cancelCooldown.current = runAtDeadline(Date.now() + seconds * 1000, () => {
      cancelCooldown.current = null;
      coolingDownRef.current = false;
      setCoolingDown(false);
    });
  }, []);

  const refresh = useCallback(() => {
    const controller = controllerRef.current;
    if (!controller || controller.signal.aborted || sessionEnded.current || coolingDownRef.current) return;
    if (inFlight.current) return;
    inFlight.current = true;
    const current = ++seq.current;
    setState((previous) =>
      previous.kind === 'ready' ? { ...previous, refreshing: true, refreshFailure: null } : { kind: 'loading' }
    );
    operationsApi.getSummary(controller.signal).then(
      (summary) => {
        if (current !== seq.current || controller.signal.aborted) return;
        inFlight.current = false;
        setState((previous) => ({
          kind: 'ready',
          summary,
          fetchedAt: new Date(),
          reads: previous.kind === 'ready' ? previous.reads + 1 : 1,
          refreshing: false,
          refreshFailure: null
        }));
      },
      (error: unknown) => {
        if (current !== seq.current || controller.signal.aborted) return;
        inFlight.current = false;
        if (isAbort(error)) return;
        if (endsSession(error)) {
          sessionEnded.current = true;
          controller.abort();
          setState({ kind: 'sessionEnded' });
          return;
        }
        const failure = toFailure(error);
        if (failure.kind === 'rateLimited' && failure.retryAfterSeconds !== null && failure.retryAfterSeconds > 0) {
          startCooldown(failure.retryAfterSeconds);
        }
        setState((previous) =>
          // Permission loss drops what was shown; any other failure keeps the last good summary, marked as old.
          previous.kind === 'ready' && failure.kind !== 'forbidden'
            ? { ...previous, refreshing: false, refreshFailure: failure }
            : { kind: 'failed', failure }
        );
      }
    );
  }, [startCooldown]);

  useEffect(() => {
    const controller = new AbortController();
    controllerRef.current = controller;
    // A request of an aborted earlier mount never settles here, so its flag must not block this mount.
    inFlight.current = false;
    refresh();
    return () => {
      controller.abort();
      cancelCooldown.current?.();
      cancelCooldown.current = null;
    };
  }, [refresh]);

  return { state, refresh, coolingDown };
}
