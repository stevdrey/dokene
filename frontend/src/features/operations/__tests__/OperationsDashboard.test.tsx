// ABOUTME: Tests the operations dashboard in jsdom with fetch answered from the shared v1 fixtures (issue 464): every
// ABOUTME: section state, loading, errors, rate limit, session end, refresh, tenant switch, no polling and accessibility.
import summaryJson from '../../../../../backend/src/test/resources/contracts/operations/v1/summary.json?raw';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { httpClient } from '@/shared/api/httpClient';
import { OperationsDashboard } from '../components/OperationsDashboard';

const valid: Record<string, unknown> = JSON.parse(summaryJson).response.valid;

interface Reply {
  status: number;
  body?: unknown;
  headers?: Record<string, string>;
}

interface Deferred {
  promise: Promise<Reply>;
  resolve: (reply: Reply) => void;
}

interface Call {
  tenant: string | undefined;
  signal: AbortSignal | undefined;
}

const ok = (name: string): Reply => ({ status: 200, body: valid[name] });

function deferred(): Deferred {
  let resolve: (reply: Reply) => void = () => {};
  const promise = new Promise<Reply>((settle) => {
    resolve = settle;
  });
  return { promise, resolve };
}

function toResponse({ status, body, headers = {} }: Reply): Response {
  const allHeaders = body === undefined ? headers : { 'Content-Type': 'application/json', ...headers };
  return new Response(body === undefined ? null : JSON.stringify(body), { status, headers: allHeaders });
}

let calls: Call[];
let replies: Array<Reply | Deferred>;

function installServer(...queue: Array<Reply | Deferred>) {
  replies = queue;
  vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
    expect(String(input)).toBe('/api/operations/summary');
    const headers = (init?.headers as Record<string, string>) ?? {};
    const signal = init?.signal ?? undefined;
    calls.push({ tenant: headers['X-Tenant-Id'], signal });
    const next = replies.length > 1 ? replies.shift()! : replies[0];
    if (!('promise' in next)) return toResponse(next);
    return new Promise<Response>((resolve, reject) => {
      signal?.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')), { once: true });
      void next.promise.then((reply) => resolve(toResponse(reply)));
    });
  });
}

function renderDashboard(tenantId = 'tenant-a') {
  httpClient.setTenantId(tenantId);
  const view = render(<OperationsDashboard workspace={{ tenantId }} />);
  return {
    ...view,
    switchTo(next: string) {
      httpClient.setTenantId(next);
      view.rerender(<OperationsDashboard workspace={{ tenantId: next }} />);
    }
  };
}

const region = (name: string) => screen.getByRole('region', { name });
const backlog = () => region('Cola de seguimientos');
const lastRun = () => region('Última ejecución del programador');
const provider = () => region('Estado del proveedor de mensajería');
const refreshButton = () => screen.getByRole('button', { name: /^Actualiza/ });

function countOf(label: string): string {
  const term = within(backlog()).getByText(label, { selector: 'dt' });
  return within(term.parentElement as HTMLElement).getByText((_, element) =>
    element?.classList.contains('operations-counts__value') ?? false
  ).textContent ?? '';
}

beforeEach(() => {
  vi.restoreAllMocks();
  calls = [];
});

afterEach(() => {
  vi.useRealTimers();
  httpClient.setTenantId(null);
});

describe('OperationsDashboard', () => {
  it('shows a loading state, then the backlog, last run and provider health', async () => {
    const reply = deferred();
    installServer(reply);
    renderDashboard();

    expect(screen.getByRole('heading', { level: 1, name: 'Operación' })).toBeInTheDocument();
    expect(screen.getByText('Cargando el estado de la operación…')).toBeInTheDocument();
    expect(refreshButton()).toBeDisabled();

    await act(async () => reply.resolve(ok('healthyWithBacklog')));
    await screen.findByRole('region', { name: 'Cola de seguimientos' });

    expect(countOf('Pendientes')).toBe('12');
    expect(countOf('Listos para procesar')).toBe('5');
    expect(countOf('En proceso')).toBe('2');
    expect(countOf('Reservas vencidas')).toBe('0');
    expect(countOf('En reintento')).toBe('1');
    expect(countOf('Agotados')).toBe('0');
    expect(countOf('Espera del más antiguo listo')).toBe('5 min 40 s');
    expect(within(backlog()).getByText(/1 seguimiento\(s\) esperan otro intento/)).toBeInTheDocument();
    expect(within(backlog()).queryByText(/agotaron sus intentos/)).not.toBeInTheDocument();

    expect(within(lastRun()).getByText('Funcionando')).toBeInTheDocument();
    expect(within(lastRun()).getByText(/no se muestra/)).toBeInTheDocument();
    expect(within(provider()).getByText('WhatsApp (Meta)')).toBeInTheDocument();
    expect(within(provider()).getByText('Operativo')).toBeInTheDocument();
    expect(within(provider()).getByText((_, el) => el?.tagName === 'TIME')).toHaveAttribute(
      'dateTime',
      '2026-11-30T14:02:11Z'
    );
    expect(refreshButton()).toBeEnabled();
    expect(calls).toEqual([expect.objectContaining({ tenant: 'tenant-a' })]);
  });

  it('shows an empty backlog, a scheduler that never ran and an unknown provider', async () => {
    installServer(ok('emptyBacklogNeverRan'));
    renderDashboard();

    expect(await screen.findByText('No hay seguimientos en cola.')).toBeInTheDocument();
    expect(countOf('Espera del más antiguo listo')).toBe('Nada listo para procesar');
    expect(within(lastRun()).getByText('Nunca ejecutado')).toBeInTheDocument();
    expect(within(provider()).getByText('Desconocido')).toBeInTheDocument();
    expect(within(provider()).getByText(/no se puede confirmar/)).toBeInTheDocument();
  });

  it('shows capped counts, retry, exhaustion, expired claims, a stale run and a degraded provider', async () => {
    installServer(ok('cappedRetryAndExhaustedStale'));
    renderDashboard();

    await screen.findByRole('region', { name: 'Cola de seguimientos' });
    expect(countOf('Pendientes')).toBe('1000+');
    expect(countOf('Listos para procesar')).toBe('1000+');
    expect(countOf('Espera del más antiguo listo')).toBe('1 d 2 h');
    expect(within(backlog()).getByText(/supera el máximo que se cuenta/)).toBeInTheDocument();
    expect(within(backlog()).getByText(/6 seguimiento\(s\) agotaron sus intentos/)).toBeInTheDocument();
    expect(within(backlog()).getByText(/41 seguimiento\(s\) esperan otro intento/)).toBeInTheDocument();
    expect(within(backlog()).getByText(/3 seguimiento\(s\) quedaron con una reserva vencida/)).toBeInTheDocument();
    expect(within(lastRun()).getByText('Sin actividad reciente')).toBeInTheDocument();
    expect(within(provider()).getByText('Degradado')).toBeInTheDocument();
  });

  it('shows a failed run and an unavailable provider', async () => {
    installServer(ok('failedRunProviderUnavailable'));
    renderDashboard();

    expect(await screen.findByText('Con fallos')).toBeInTheDocument();
    expect(within(provider()).getByText('No disponible')).toBeInTheDocument();
    expect(within(provider()).getByText(/Los envíos están en pausa/)).toBeInTheDocument();
    expect(within(backlog()).getByText(/2 seguimiento\(s\) agotaron sus intentos/)).toBeInTheDocument();
  });

  it('shows a disabled scheduler', async () => {
    installServer(ok('schedulerDisabled'));
    renderDashboard();

    expect(await screen.findByText('Desactivado')).toBeInTheDocument();
    expect(within(lastRun()).getByText(/El servidor que respondió no ejecuta el procesamiento automático/)).toBeInTheDocument();
  });

  it('says a section is unavailable instead of showing zero or healthy', async () => {
    installServer(ok('everySectionUnavailable'));
    renderDashboard();

    await screen.findByRole('region', { name: 'Cola de seguimientos' });
    for (const section of [backlog(), lastRun(), provider()]) {
      expect(within(section).getByText('No disponible')).toBeInTheDocument();
      expect(within(section).getByText(/No se pudo leer esta sección/)).toBeInTheDocument();
    }
    expect(screen.queryByText('0')).not.toBeInTheDocument();
    expect(screen.queryByText('No hay seguimientos en cola.')).not.toBeInTheDocument();
    expect(screen.queryByText('Operativo')).not.toBeInTheDocument();
    expect(screen.queryByText('Funcionando')).not.toBeInTheDocument();
  });

  it('keeps the other sections when only the backlog is unavailable', async () => {
    installServer(ok('onlyBacklogUnavailable'));
    renderDashboard();

    expect(await screen.findByText('Funcionando')).toBeInTheDocument();
    expect(within(backlog()).getByText('No disponible')).toBeInTheDocument();
    expect(within(provider()).getByText('Operativo')).toBeInTheDocument();
  });

  it('reads an unknown state from a newer server as unavailable', async () => {
    installServer({
      status: 200,
      body: { ...(valid.healthyWithBacklog as object), lastRun: { availability: 'AVAILABLE', state: 'PAUSED' } }
    });
    renderDashboard();

    await screen.findByText('Operativo');
    expect(within(lastRun()).getByText('No disponible')).toBeInTheDocument();
    expect(screen.queryByText('PAUSED')).not.toBeInTheDocument();
  });

  it('never renders identifiers or members outside the contract', async () => {
    installServer({
      status: 200,
      body: {
        ...(valid.healthyWithBacklog as object),
        tenantId: '7a5c0000-0000-4000-8000-00000000dead',
        providerHealth: {
          ...((valid.healthyWithBacklog as Record<string, object>).providerHealth),
          lastSignalAt: '2026-11-30T15:00:00Z'
        }
      }
    });
    const { container } = renderDashboard();

    await screen.findByText('Operativo');
    expect(container.innerHTML).not.toContain('dead');
    expect(container.innerHTML).not.toContain('2026-11-30T15:00:00Z');
    expect(container.innerHTML).not.toContain('META_WHATSAPP');
  });

  describe('failures', () => {
    it('shows access denied without a retry on 403', async () => {
      installServer({ status: 403 });
      renderDashboard();

      const alert = await screen.findByRole('alert');
      expect(alert).toHaveTextContent('No tienes permiso para ver la operación de este espacio de trabajo.');
      expect(within(alert).queryByRole('button')).not.toBeInTheDocument();
      expect(screen.queryByRole('button', { name: /^Actualiza/ })).not.toBeInTheDocument();
      expect(screen.queryByRole('region')).not.toBeInTheDocument();
    });

    it('asks to wait for the Retry-After seconds on 429', async () => {
      installServer({ status: 429, headers: { 'Retry-After': '7' } });
      renderDashboard();

      const alert = await screen.findByRole('alert');
      expect(alert).toHaveTextContent('Se consultó el estado demasiadas veces seguidas. Espera 7 s antes de volver a actualizar.');
    });

    it('blocks both retry controls until Retry-After has passed, then retries on request', async () => {
      installServer({ status: 429, headers: { 'Retry-After': '1' } }, ok('healthyWithBacklog'));
      renderDashboard();

      const alert = await screen.findByRole('alert');
      const retry = within(alert).getByRole('button', { name: 'Reintentar' });
      expect(retry).toBeDisabled();
      expect(refreshButton()).toBeDisabled();
      fireEvent.click(retry);
      fireEvent.click(refreshButton());
      expect(calls).toHaveLength(1);

      await waitFor(() => expect(retry).toBeEnabled(), { timeout: 2500 });
      expect(refreshButton()).toBeEnabled();
      fireEvent.click(retry);
      expect(await screen.findByText('Funcionando')).toBeInTheDocument();
      expect(calls).toHaveLength(2);
    });

    it('keeps a refresh 429 cooldown on the header button while showing the old data', async () => {
      installServer(ok('healthyWithBacklog'), { status: 429, headers: { 'Retry-After': '30' } });
      renderDashboard();
      await screen.findByText('Funcionando');

      fireEvent.click(refreshButton());
      expect(await screen.findByRole('alert')).toHaveTextContent('Espera 30 s');
      expect(refreshButton()).toBeDisabled();
      fireEvent.click(refreshButton());
      expect(calls).toHaveLength(2);
      expect(screen.getByText('Funcionando')).toBeInTheDocument();
    });

    it('shows a friendly message on 500 without any server detail', async () => {
      installServer({ status: 500 });
      renderDashboard();

      const alert = await screen.findByRole('alert');
      expect(alert).toHaveTextContent(/Ocurrió un problema en el servidor/);
      expect(within(alert).getByRole('button', { name: 'Reintentar' })).toBeInTheDocument();
    });

    it('never shows text from an error body', async () => {
      installServer({ status: 500, body: { message: 'upstream db-primary-2 timeout' } });
      renderDashboard();

      const alert = await screen.findByRole('alert');
      expect(alert).toHaveTextContent(/Ocurrió un problema en el servidor/);
      expect(alert).not.toHaveTextContent('db-primary-2');
    });

    it('shows a generic message when the network fails', async () => {
      vi.spyOn(globalThis, 'fetch').mockRejectedValue(new TypeError('Failed to fetch http://internal-host'));
      renderDashboard();

      const alert = await screen.findByRole('alert');
      expect(alert).toHaveTextContent('No se pudo obtener el estado de la operación.');
      expect(alert).not.toHaveTextContent('internal-host');
    });

    it('ends quietly when the session expires and stops reading', async () => {
      installServer({ status: 401 });
      renderDashboard();

      expect(await screen.findByText(/Tu sesión terminó/)).toBeInTheDocument();
      expect(screen.queryByRole('button', { name: /Actualizar/ })).not.toBeInTheDocument();
      expect(calls).toHaveLength(1);
    });
  });

  describe('refresh', () => {
    it('reads again only on request and announces the new data', async () => {
      const second = deferred();
      installServer(ok('healthyWithBacklog'), second);
      renderDashboard();
      await screen.findByText('Funcionando');
      expect(screen.getByRole('status')).toHaveTextContent('');

      fireEvent.click(refreshButton());
      expect(refreshButton()).toBeDisabled();
      expect(refreshButton()).toHaveTextContent('Actualizando…');
      fireEvent.click(refreshButton());
      expect(calls).toHaveLength(2);

      await act(async () => second.resolve(ok('failedRunProviderUnavailable')));
      expect(await screen.findByText('Con fallos')).toBeInTheDocument();
      expect(screen.getByRole('status')).toHaveTextContent(/Estado de la operación actualizado/);
      expect(refreshButton()).toBeEnabled();
    });

    it('keeps the previous data with a warning when a refresh fails', async () => {
      installServer(ok('healthyWithBacklog'), { status: 503 });
      renderDashboard();
      await screen.findByText('Funcionando');

      fireEvent.click(refreshButton());
      const alert = await screen.findByRole('alert');
      expect(alert).toHaveTextContent('No se pudo actualizar. Se muestran los datos anteriores.');
      expect(screen.getByText('Funcionando')).toBeInTheDocument();
      expect(screen.getByRole('status')).toHaveTextContent('');
    });

    it('drops the shown data when a refresh is denied', async () => {
      installServer(ok('healthyWithBacklog'), { status: 403 });
      renderDashboard();
      await screen.findByText('Funcionando');

      fireEvent.click(refreshButton());
      expect(await screen.findByRole('alert')).toHaveTextContent('No tienes permiso');
      expect(screen.queryByText('Funcionando')).not.toBeInTheDocument();
      expect(screen.queryByRole('region')).not.toBeInTheDocument();
    });

    it('does not poll while the dashboard stays open', async () => {
      installServer(ok('healthyWithBacklog'));
      renderDashboard();
      await screen.findByText('Funcionando');

      vi.useFakeTimers();
      await act(async () => {
        vi.advanceTimersByTime(10 * 60 * 1000);
      });
      expect(calls).toHaveLength(1);
    });
  });

  describe('tenant switch', () => {
    it('aborts the previous read, never shows its late reply and reads the new tenant', async () => {
      const first = deferred();
      installServer(first, ok('failedRunProviderUnavailable'));
      const view = renderDashboard('tenant-a');
      expect(calls[0].tenant).toBe('tenant-a');

      view.switchTo('tenant-b');
      expect(calls[0].signal?.aborted).toBe(true);
      await act(async () => first.resolve(ok('healthyWithBacklog')));

      expect(await screen.findByText('Con fallos')).toBeInTheDocument();
      expect(screen.queryByText('Funcionando')).not.toBeInTheDocument();
      expect(calls[1].tenant).toBe('tenant-b');
    });

    it('clears the previous tenant data before the new read lands', async () => {
      const second = deferred();
      installServer(ok('healthyWithBacklog'), second);
      const view = renderDashboard('tenant-a');
      await screen.findByText('Funcionando');

      view.switchTo('tenant-b');
      expect(screen.queryByText('Funcionando')).not.toBeInTheDocument();
      expect(screen.getByText('Cargando el estado de la operación…')).toBeInTheDocument();

      await act(async () => second.resolve(ok('schedulerDisabled')));
      expect(await screen.findByText('Desactivado')).toBeInTheDocument();
    });
  });

  describe('accessibility', () => {
    it('uses one page heading, a labelled region per section and text for every state', async () => {
      installServer(ok('cappedRetryAndExhaustedStale'));
      renderDashboard();
      await screen.findByText('Degradado');

      expect(screen.getAllByRole('heading', { level: 1 })).toHaveLength(1);
      expect(screen.getAllByRole('heading', { level: 2 }).map((h) => h.textContent)).toEqual([
        'Cola de seguimientos',
        'Última ejecución del programador',
        'Estado del proveedor de mensajería'
      ]);
      expect(screen.getAllByRole('region')).toHaveLength(3);
      expect(within(backlog()).getAllByRole('term')).toHaveLength(7);
      expect(screen.getByRole('status')).toHaveAttribute('aria-live', 'polite');
    });

    it('keeps the refresh control reachable by keyboard', async () => {
      installServer(ok('healthyWithBacklog'));
      renderDashboard();
      await screen.findByText('Funcionando');

      refreshButton().focus();
      expect(refreshButton()).toHaveFocus();
      expect(refreshButton().tagName).toBe('BUTTON');
      expect(refreshButton()).toHaveAttribute('type', 'button');
    });
  });
});
