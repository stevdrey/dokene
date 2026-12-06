// ABOUTME: Tests the app's operations tab (issue 464): every workspace role reaches the dashboard of the active
// ABOUTME: workspace from the sidebar and the mobile "Más" page, and no workspace gets a note. The dashboard is stubbed.
import React from 'react';
import { fireEvent, render, screen } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';
import { useSession } from './features/auth/SessionContext';
import { useTenant } from './features/tenants/TenantContext';

vi.mock('./features/auth/SessionContext', () => ({
  SessionProvider: ({ children }: { children: React.ReactNode }) => <>{children}</>,
  useSession: vi.fn()
}));

vi.mock('./features/tenants/TenantContext', async (importOriginal) => {
  const actual = await importOriginal<typeof import('./features/tenants/TenantContext')>();
  return {
    ...actual,
    TenantProvider: ({ children }: { children: React.ReactNode }) => <>{children}</>,
    useTenant: vi.fn()
  };
});

vi.mock('./features/followups/components/FollowUpWorkbench', () => ({
  FollowUpWorkbench: () => <p>Seguimientos</p>
}));

vi.mock('./features/operations/components/OperationsDashboard', () => ({
  OperationsDashboard: ({ workspace }: { workspace: { tenantId: string } }) => <p>Tablero {workspace.tenantId}</p>
}));

function setWorkspace(activeWorkspace: { tenantId: string; displayName: string; role: string } | null) {
  vi.mocked(useTenant).mockReturnValue({
    status: 'ready',
    workspaces: activeWorkspace ? [activeWorkspace] : [],
    activeWorkspace,
    error: null,
    switchWorkspace: vi.fn(),
    refreshWorkspaces: vi.fn(),
    provisionWorkspace: vi.fn()
  });
}

beforeEach(() => {
  vi.restoreAllMocks();
  vi.mocked(useSession).mockReturnValue({
    status: 'authenticated',
    identityId: 'd45b7f64-9917-4a62-b3fc-2c963f66afa6',
    csrfToken: 'csrf-123',
    wasSessionEnded: false,
    error: null,
    loginUrl: '/login',
    checkSession: vi.fn(),
    logout: vi.fn()
  });
});

describe('App operations tab', () => {
  // FOLLOWUP_READ, which the route requires, is held by all four roles (ADR 0042 §2); the backend stays authoritative.
  it.each(['OWNER', 'ADMIN', 'OPERATOR', 'VIEWER'])('opens the dashboard of the active workspace for %s', (role) => {
    setWorkspace({ tenantId: 't-1', displayName: 'Café & Taller Artesano', role });
    render(<App />);

    const navItem = screen.getByRole('button', { name: 'Operación' });
    fireEvent.click(navItem);

    expect(screen.getByText('Tablero t-1')).toBeInTheDocument();
    expect(navItem).toHaveAttribute('aria-current', 'page');
  });

  it('opens the dashboard from the mobile "Más" page', () => {
    setWorkspace({ tenantId: 't-1', displayName: 'Café & Taller Artesano', role: 'VIEWER' });
    render(<App />);

    const more = screen.getByRole('button', { name: 'Más opciones', hidden: true });
    fireEvent.click(more);
    fireEvent.click(screen.getByRole('button', { name: 'Abrir Operación' }));

    expect(screen.getByText('Tablero t-1')).toBeInTheDocument();
    // The bottom bar keeps "Más" as the current tab for pages reached from it.
    expect(more).toHaveAttribute('aria-current', 'page');
    expect(more).toHaveClass('active');
  });

  it('shows a note instead of a dashboard when no workspace is selected', () => {
    setWorkspace(null);
    render(<App />);

    fireEvent.click(screen.getByRole('button', { name: 'Operación' }));

    expect(screen.getByText('Selecciona un espacio de trabajo para ver su operación.')).toBeInTheDocument();
    expect(screen.queryByText(/^Tablero/)).not.toBeInTheDocument();
  });
});
