// ABOUTME: The three read-only cards of the operations dashboard: backlog with retry and exhaustion, the scheduler's
// ABOUTME: last run, and provider health. An unavailable section says so in words and never shows zero or healthy.
import { useId, type ReactNode } from 'react';
import { Badge } from '@/shared/components/Badge';
import type { Backlog, LastRun, ProviderHealth, Section } from '../types';
import {
  BACKLOG_ROWS,
  COPY,
  LAST_RUN_COPY,
  PROVIDER_COPY,
  PROVIDER_NAMES,
  formatAge,
  formatCount,
  formatInstant,
  type StateCopy
} from '../utils/operationsCopy';

function Card({ title, children, wide = false }: { title: string; children: ReactNode; wide?: boolean }) {
  const headingId = useId();
  return (
    <section
      className={`operations-card${wide ? ' operations-card--wide' : ''}`}
      aria-labelledby={headingId}
    >
      <h2 id={headingId} className="operations-card__heading">
        {title}
      </h2>
      {children}
    </section>
  );
}

function Unavailable() {
  return (
    <div className="operations-card__unavailable">
      <Badge variant="neutral">{COPY.sectionUnavailable}</Badge>
      <p>{COPY.sectionUnavailableDetail}</p>
    </div>
  );
}

function StateSummary({ copy }: { copy: StateCopy }) {
  return (
    <div className="operations-card__state">
      <Badge variant={copy.tone}>{copy.label}</Badge>
      <p>{copy.description}</p>
    </div>
  );
}

export function BacklogCard({ section }: { section: Section<Backlog> }) {
  if (section.kind === 'unavailable') {
    return (
      <Card title={COPY.backlogHeading} wide>
        <Unavailable />
      </Card>
    );
  }
  const backlog = section.value;
  const empty = BACKLOG_ROWS.every(({ key }) => backlog[key].count === 0);
  const anyCapped = BACKLOG_ROWS.some(({ key }) => backlog[key].capped);
  const notices: Array<{ key: string; tone: 'error' | 'warning'; text: string }> = [];
  if (backlog.exhausted.count > 0) {
    notices.push({ key: 'exhausted', tone: 'error', text: COPY.exhaustedNotice(formatCount(backlog.exhausted)) });
  }
  if (backlog.retry.count > 0) {
    notices.push({ key: 'retry', tone: 'warning', text: COPY.retryNotice(formatCount(backlog.retry)) });
  }
  if (backlog.expiredClaims.count > 0) {
    notices.push({ key: 'expired', tone: 'warning', text: COPY.expiredNotice(formatCount(backlog.expiredClaims)) });
  }

  return (
    <Card title={COPY.backlogHeading} wide>
      {empty && <p className="operations-card__empty">{COPY.backlogEmpty}</p>}
      <dl className="operations-counts">
        {BACKLOG_ROWS.map(({ key, label, hint }) => (
          <div key={key} className="operations-counts__item">
            <dt>{label}</dt>
            <dd>
              <span className="operations-counts__value">{formatCount(backlog[key])}</span>
              <span className="operations-counts__hint">{hint}</span>
            </dd>
          </div>
        ))}
        <div className="operations-counts__item">
          <dt>{COPY.oldestDue}</dt>
          <dd>
            <span className="operations-counts__value">
              {backlog.oldestDueAgeSeconds === null ? COPY.nothingDue : formatAge(backlog.oldestDueAgeSeconds)}
            </span>
          </dd>
        </div>
      </dl>
      {notices.length > 0 && (
        <ul className="operations-notices">
          {notices.map((notice) => (
            <li key={notice.key} className={`operations-notice operations-notice--${notice.tone}`}>
              {notice.text}
            </li>
          ))}
        </ul>
      )}
      {anyCapped && <p className="operations-card__note">{COPY.cappedNote}</p>}
    </Card>
  );
}

export function LastRunCard({ section }: { section: Section<LastRun> }) {
  return (
    <Card title={COPY.lastRunHeading}>
      {section.kind === 'unavailable' ? (
        <Unavailable />
      ) : (
        <>
          <StateSummary copy={LAST_RUN_COPY[section.value.state]} />
          <p className="operations-card__note">{COPY.lastRunPrivacy}</p>
        </>
      )}
    </Card>
  );
}

export function ProviderHealthCard({ section }: { section: Section<ProviderHealth> }) {
  return (
    <Card title={COPY.providerHeading}>
      {section.kind === 'unavailable' ? (
        <Unavailable />
      ) : (
        <>
          <p className="operations-card__provider">{PROVIDER_NAMES[section.value.provider]}</p>
          <StateSummary copy={PROVIDER_COPY[section.value.state]} />
          <p className="operations-card__note">
            {COPY.providerLastChange}{' '}
            <time dateTime={section.value.stateChangedAt}>{formatInstant(section.value.stateChangedAt)}</time>
          </p>
        </>
      )}
    </Card>
  );
}
