// ABOUTME: The operations dashboard of the active workspace (issue 464): backlog, last run and provider health from
// ABOUTME: GET /api/operations/summary, with loading, failure, rate limit and session end states. Read only, no polling.
import { Button } from '@/shared/components/Button';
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

  // Announces each refresh that landed (not the first read); the time keeps the text new for every refresh.
  const announcement =
    state.kind === 'ready' && state.reads > 1 && !state.refreshing && !state.refreshFailure
      ? `${COPY.refreshed} ${formatClock(state.fetchedAt)}`
      : '';

  const header = (
    <header className="operations-dashboard__header">
      <div className="operations-dashboard__title">
        <h1 className="operations-dashboard__heading">{COPY.heading}</h1>
        <p className="operations-dashboard__intro">{COPY.intro}</p>
      </div>
      {state.kind !== 'sessionEnded' && !forbidden && (
        <div className="operations-dashboard__actions">
          <Button type="button" variant="secondary" onClick={refresh} disabled={busy || coolingDown} aria-busy={busy}>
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
    <div className="operations-dashboard">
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
            <Button type="button" variant="secondary" onClick={refresh} disabled={coolingDown}>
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
