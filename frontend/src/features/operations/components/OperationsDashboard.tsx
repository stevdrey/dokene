// ABOUTME: The operations dashboard of the active workspace (issue 464): backlog, last run and provider health from
// ABOUTME: GET /api/operations/summary, with loading, failure, rate limit and session end states. Read only, no polling.
import { useLayoutEffect, useRef } from 'react';
import { Button } from '@/shared/components/Button';
import { isFocusLost } from '@/shared/utils/focus';
import { useOperationsSummary, type Failure } from '../hooks/useOperationsSummary';
import { COPY, formatClock } from '../utils/operationsCopy';
import { BacklogCard, LastRunCard, ProviderHealthCard } from './OperationsSections';
import './OperationsDashboard.css';

interface OperationsDashboardProps {
  workspace: { tenantId: string };
}

export function OperationsDashboard({ workspace }: OperationsDashboardProps) {
  // Keying by tenant remounts the view on a switch, so nothing read for the previous tenant renders even once.
  return <OperationsDashboardView key={workspace.tenantId} />;
}

function failureText(failure: Failure): string {
  if (failure.kind === 'forbidden') return COPY.forbidden;
  if (failure.kind === 'rateLimited') {
    const wait =
      failure.retryAfterSeconds === null ? COPY.rateLimitedWaitUnknown : COPY.rateLimitedWait(failure.retryAfterSeconds);
    return `${COPY.rateLimited} ${wait}`;
  }
  return failure.message;
}

function OperationsDashboardView() {
  const { state, refresh, coolingDown } = useOperationsSummary();
  const fetchedAt = state.kind === 'ready' ? state.fetchedAt : null;
  const busy = state.kind === 'loading' || (state.kind === 'ready' && state.refreshing);
  // A denied workspace gets no retry anywhere: neither the alert nor the header offers one.
  const forbidden = state.kind === 'failed' && state.failure.kind === 'forbidden';
  // Busy or cooling down, the controls stay focusable (aria-disabled, activation ignored) instead of natively
  // disabled: browsers drop focus from a disabled button, losing the keyboard place.
  const blocked = busy || coolingDown;
  const activate = () => {
    if (!blocked) refresh();
  };

  // Focus recovery, as in the AI assistant panel (#525): activating a control may remove it (Reintentar gives way to
  // the loading state; a 403 removes every retry). Once a commit leaves focus on the body, focus moves to the header
  // refresh control, or the page heading when there is none. Focus the operator moved elsewhere is kept. Layout
  // effects run in the same commit as the outcome, so a click arriving between commits cannot be missed.
  const headingRef = useRef<HTMLHeadingElement>(null);
  const refreshRef = useRef<HTMLButtonElement>(null);
  const focusRecovery = useRef(false);
  const awaitingOutcome = useRef(false);
  useLayoutEffect(() => {
    awaitingOutcome.current = busy;
    if (!focusRecovery.current) return;
    if (isFocusLost()) (refreshRef.current ?? headingRef.current)?.focus();
    // The marker lives until the activation's outcome has rendered, which may remove the control focus went to.
    if (!busy) focusRecovery.current = false;
  });

  // Announces each refresh that landed (not the first read); the time keeps the text new for every refresh.
  const announcement =
    state.kind === 'ready' && state.reads > 1 && !state.refreshing && !state.refreshFailure
      ? `${COPY.refreshed} ${formatClock(state.fetchedAt)}`
      : '';

  const header = (
    <header className="operations-dashboard__header">
      <div className="operations-dashboard__title">
        <h1 ref={headingRef} tabIndex={-1} className="operations-dashboard__heading">
          {COPY.heading}
        </h1>
        <p className="operations-dashboard__intro">{COPY.intro}</p>
      </div>
      {state.kind !== 'sessionEnded' && !forbidden && (
        <div className="operations-dashboard__actions">
          <Button
            ref={refreshRef}
            type="button"
            variant="secondary"
            onClick={activate}
            aria-disabled={blocked || undefined}
            aria-busy={busy || undefined}
          >
            {busy && state.kind === 'ready' ? COPY.refreshing : COPY.refresh}
          </Button>
          {fetchedAt && (
            <p className="operations-dashboard__updated">
              {COPY.updatedAt} <time dateTime={fetchedAt.toISOString()}>{formatClock(fetchedAt)}</time>
            </p>
          )}
        </div>
      )}
    </header>
  );

  return (
    <div
      className="operations-dashboard"
      onClickCapture={(event) => {
        if (event.target instanceof Element && event.target.closest('button')) {
          focusRecovery.current = true;
          // A click that starts nothing (an aria-disabled control) must not leave the marker armed for a later render.
          requestAnimationFrame(() => {
            if (!awaitingOutcome.current) focusRecovery.current = false;
          });
        }
      }}
    >
      {header}
      <div role="status" aria-live="polite" className="sr-only">
        {announcement}
      </div>

      {state.kind === 'loading' && (
        <p role="status" className="operations-dashboard__placeholder">
          {COPY.loading}
        </p>
      )}

      {state.kind === 'sessionEnded' && <p className="operations-dashboard__placeholder">{COPY.sessionEnded}</p>}

      {state.kind === 'failed' && (
        <div role="alert" className="operations-dashboard__error">
          <p>{failureText(state.failure)}</p>
          {state.failure.kind !== 'forbidden' && (
            <Button type="button" variant="secondary" onClick={activate} aria-disabled={blocked || undefined}>
              {COPY.retry}
            </Button>
          )}
        </div>
      )}

      {state.kind === 'ready' && (
        <>
          {state.refreshFailure && (
            <div role="alert" className="operations-dashboard__warning">
              {COPY.refreshFailedKeeping} {failureText(state.refreshFailure)}
            </div>
          )}
          <div className="operations-dashboard__grid">
            <BacklogCard section={state.summary.backlog} />
            <LastRunCard section={state.summary.lastRun} />
            <ProviderHealthCard section={state.summary.providerHealth} />
          </div>
        </>
      )}
    </div>
  );
}
