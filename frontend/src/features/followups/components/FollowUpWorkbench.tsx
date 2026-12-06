import React, { useState, useEffect, useLayoutEffect, useCallback, useMemo, useRef } from 'react';
import { useTenant } from '@/features/tenants/TenantContext';
import { QueueItemResponse, FollowUpStatus } from '@/features/followups/types';
import { followUpApi } from '@/features/followups/api/followUpApi';
import { FollowUpCard } from './FollowUpCard';
import { FollowUpDetail } from './FollowUpDetail';
import type { QueueRefreshReason } from '@/features/followups/hooks/useFollowUpAssistant';
import { Button } from '@/shared/components/Button';
import { isFocusLost } from '@/shared/utils/focus';
import { getCalendarDateInTimeZone } from '../utils/dateUtils';
import { ApiError } from '@/shared/api/httpClient';
import './FollowUpLayout.css';

interface FollowUpWorkbenchProps {
  onNavigateToCustomer: (customerId: string) => void;
}

// Safety cap for the extra pages followed to find a selected customer that is still due.
const MAX_SELECTED_SEARCH_PAGES = 20;

type LoadMoreSource = 'list' | 'search' | 'empty';

// Below 1024px the workbench stacks the queue and the detail.
const MOBILE_LAYOUT_QUERY = '(max-width: 1023.98px)';

// The due queue only holds DUE/OVERDUE customers (only OVERDUE under the "Vencidos" filter), so one
// eligibility lookup tells whether a missing selected customer can still be on a later page.
async function isInQueue(
  customerId: string,
  statusFilter: FollowUpStatus | undefined,
  signal: AbortSignal
): Promise<boolean> {
  try {
    const evaluation = await followUpApi.getFollowUpEligibility(customerId, signal);
    if (!evaluation.eligible) return false;
    return statusFilter === 'OVERDUE'
      ? evaluation.status === 'OVERDUE'
      : evaluation.status === 'DUE' || evaluation.status === 'OVERDUE';
  } catch {
    return false;
  }
}

export const FollowUpWorkbench: React.FC<FollowUpWorkbenchProps> = ({ onNavigateToCustomer }) => {
  const { activeWorkspace } = useTenant();
  const canWrite = activeWorkspace?.role ? activeWorkspace.role !== 'VIEWER' : true;
  // UI affordance only: the backend enforces FOLLOWUP_EVALUATE / MESSAGE_DRAFT on every AI request.
  const canUseAi = canWrite;
  const [items, setItems] = useState<QueueItemResponse[]>([]);
  const [nextCursor, setNextCursor] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [loadingMore, setLoadingMore] = useState(false);
  // True while an AI-triggered background refresh replaces the queue: pagination must wait,
  // otherwise a page fetched from the old cursor could land after the refreshed pages.
  const [backgroundRefreshing, setBackgroundRefreshing] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [conflictNotice, setConflictNotice] = useState<string | null>(null);
  const [tenantTimeZone, setTenantTimeZone] = useState<string | undefined>(undefined);

  const [selectedCustomerId, setSelectedCustomerId] = useState<string | null>(null);
  const [activeFilter, setActiveFilter] = useState<'ALL' | 'OVERDUE'>('ALL');
  const [searchQuery, setSearchQuery] = useState('');

  const [policyError, setPolicyError] = useState<string | null>(null);
  const [isPolicyLoading, setIsPolicyLoading] = useState(false);

  const requestGenerationRef = useRef(0);
  const loadMoreAbortControllerRef = useRef<AbortController | null>(null);
  const queueAbortControllerRef = useRef<AbortController | null>(null);
  const lastFetchedTenantDateRef = useRef<string>('');
  const tenantTimeZoneRef = useRef<string | undefined>(undefined);
  const policyGenerationRef = useRef(0);
  const policyAbortControllerRef = useRef<AbortController | null>(null);
  // Keyboard focus around paging: a "Cargar más" button is removed once no page remains, and a
  // failed page replaces the queue with the error view, which drops focus to the body. The
  // activated source is remembered so focus can be put back once the page renders.
  const loadMoreButtonsRef = useRef<Record<LoadMoreSource, HTMLButtonElement | null>>({
    list: null,
    search: null,
    empty: null
  });
  const loadMoreFocusRef = useRef<{ source: LoadMoreSource; newIds: string[]; armed: boolean } | null>(null);
  const searchInputRef = useRef<HTMLInputElement>(null);
  const retryButtonRef = useRef<HTMLButtonElement>(null);

  // Detect mobile width (< 1024px) for responsive split vs stacked view; notified only on crossings.
  const [isMobile, setIsMobile] = useState(() =>
    typeof window !== 'undefined' && typeof window.matchMedia === 'function'
      ? window.matchMedia(MOBILE_LAYOUT_QUERY).matches
      : false
  );

  useEffect(() => {
    if (typeof window.matchMedia !== 'function') return;
    const query = window.matchMedia(MOBILE_LAYOUT_QUERY);
    const handleChange = () => setIsMobile(query.matches);
    handleChange();
    query.addEventListener('change', handleChange);
    return () => query.removeEventListener('change', handleChange);
  }, []);

  // Fetch tenant policy time zone with generation and abort protection
  useEffect(() => {
    // Synchronously clear previous tenant time zone
    setTenantTimeZone(undefined);
    tenantTimeZoneRef.current = undefined;
    setPolicyError(null);

    policyGenerationRef.current += 1;
    const currentGeneration = policyGenerationRef.current;

    if (policyAbortControllerRef.current) {
      policyAbortControllerRef.current.abort();
      policyAbortControllerRef.current = null;
    }
    const controller = new AbortController();
    policyAbortControllerRef.current = controller;
    setIsPolicyLoading(true);

    followUpApi
      .getTenantFollowUpPolicy(controller.signal)
      .then(({ policy }) => {
        if (policyGenerationRef.current === currentGeneration && !controller.signal.aborted) {
          if (policy?.timeZone) {
            tenantTimeZoneRef.current = policy.timeZone;
            setTenantTimeZone(policy.timeZone);
          }
        }
      })
      .catch((err) => {
        if (controller.signal.aborted) return;
        if (policyGenerationRef.current === currentGeneration) {
          setPolicyError(
            err instanceof Error ? err.message : 'Error al cargar la política del espacio comercial.'
          );
        }
      })
      .finally(() => {
        if (policyGenerationRef.current === currentGeneration) {
          setIsPolicyLoading(false);
        }
      });

    return () => {
      controller.abort();
      if (policyAbortControllerRef.current === controller) {
        policyAbortControllerRef.current = null;
      }
    };
  }, [activeWorkspace?.tenantId]);

  const retryPolicy = useCallback(async () => {
    policyGenerationRef.current += 1;
    const currentGeneration = policyGenerationRef.current;

    if (policyAbortControllerRef.current) {
      policyAbortControllerRef.current.abort();
      policyAbortControllerRef.current = null;
    }
    const controller = new AbortController();
    policyAbortControllerRef.current = controller;

    setIsPolicyLoading(true);
    setPolicyError(null);

    try {
      const { policy } = await followUpApi.getTenantFollowUpPolicy(controller.signal);
      if (policyGenerationRef.current === currentGeneration && !controller.signal.aborted) {
        if (policy?.timeZone) {
          tenantTimeZoneRef.current = policy.timeZone;
          setTenantTimeZone(policy.timeZone);
        }
      }
    } catch (err) {
      if (controller.signal.aborted) return;
      if (policyGenerationRef.current === currentGeneration) {
        setPolicyError(
          err instanceof Error ? err.message : 'Error al cargar la política del espacio comercial.'
        );
      }
    } finally {
      if (policyGenerationRef.current === currentGeneration) {
        setIsPolicyLoading(false);
      }
    }
  }, []);

  // Starts a queue request: invalidates and aborts in-flight pagination and queue fetches, and
  // returns the new generation, its controller and the tenant-local date it started on.
  const beginQueueRequest = useCallback(() => {
    requestGenerationRef.current += 1;
    const generation = requestGenerationRef.current;
    const startDate = tenantTimeZoneRef.current
      ? getCalendarDateInTimeZone(0, tenantTimeZoneRef.current)
      : null;

    if (loadMoreAbortControllerRef.current) {
      loadMoreAbortControllerRef.current.abort();
      loadMoreAbortControllerRef.current = null;
    }
    // The superseded page will never render, so it must not trigger focus recovery.
    loadMoreFocusRef.current = null;
    setLoadingMore(false);

    if (queueAbortControllerRef.current) {
      queueAbortControllerRef.current.abort();
      queueAbortControllerRef.current = null;
    }
    const controller = new AbortController();
    queueAbortControllerRef.current = controller;
    return { generation, controller, startDate };
  }, []);

  // Applies a fetched queue when its request is still the current one.
  const commitQueuePage = useCallback(
    (
      page: { items: QueueItemResponse[]; nextCursor: string | null },
      request: { generation: number; controller: AbortController; startDate: string | null }
    ): 'applied' | 'superseded' | 'date-rolled' => {
      if (requestGenerationRef.current !== request.generation || request.controller.signal.aborted) {
        return 'superseded';
      }
      const completionDate = tenantTimeZoneRef.current
        ? getCalendarDateInTimeZone(0, tenantTimeZoneRef.current)
        : null;
      if (request.startDate && completionDate && request.startDate !== completionDate) {
        // Crossed tenant midnight during the in-flight fetch: the caller refetches the new day's queue
        return 'date-rolled';
      }

      setItems(page.items || []);
      setNextCursor(page.nextCursor || null);
      lastFetchedTenantDateRef.current = completionDate || request.startDate || '';

      // Preserve existing selection if still present in returned items
      setSelectedCustomerId((prevId) => {
        if (prevId && page.items?.some((it) => it.customerId === prevId)) {
          return prevId;
        }
        // Desktop auto-selection is owned by the filtered-selection sync effect.
        return null;
      });
      return 'applied';
    },
    []
  );

  // Centralized queue replacement: invalidates and aborts in-flight pagination, clears loadingMore,
  // and fetches the replacement first page under a new generation. Resolves true only when it was applied.
  const replaceQueue = useCallback(
    async (statusFilter?: FollowUpStatus): Promise<boolean> => {
      const request = beginQueueRequest();
      setBackgroundRefreshing(false);
      setLoading(true);
      setError(null);
      let applied = false;
      try {
        const page = await followUpApi.getFollowUpQueue(
          { status: statusFilter, limit: 50 },
          request.controller.signal
        );
        const outcome = commitQueuePage(page, request);
        if (outcome === 'date-rolled') {
          return replaceQueue(statusFilter);
        }
        applied = outcome === 'applied';
      } catch (err) {
        if (err instanceof Error && err.name === 'AbortError') return false;
        if (requestGenerationRef.current === request.generation) {
          setError(err instanceof Error ? err.message : 'Error al cargar la lista de seguimientos.');
        }
      } finally {
        if (requestGenerationRef.current === request.generation) {
          setLoading(false);
        }
      }
      return applied;
    },
    [beginQueueRequest, commitQueuePage]
  );

  // Reloads the queue for the AI assistant without unmounting the detail: no full-screen spinner or
  // error, and failures are reported through the returned boolean. It reloads as many pages as the
  // operator had already loaded (so a customer selected from a later page is found again) and, if the
  // selected customer is still missing, follows the cursor further only while it is still due.
  const refreshLoadedQueue = useCallback(
    async (
      statusFilter: FollowUpStatus | undefined,
      context: { loadedCount: number; selectedId: string | null }
    ): Promise<boolean> => {
      const request = beginQueueRequest();
      const { signal } = request.controller;
      const isCurrent = () => requestGenerationRef.current === request.generation && !signal.aborted;
      setBackgroundRefreshing(true);
      let applied = false;
      try {
        const first = await followUpApi.getFollowUpQueue({ status: statusFilter, limit: 50 }, signal);
        let collected = first.items || [];
        let cursor = first.nextCursor || null;
        const loadNext = async () => {
          const next = await followUpApi.getFollowUpQueue({ status: statusFilter, cursor: cursor!, limit: 50 }, signal);
          collected = [...collected, ...(next.items || [])];
          cursor = next.nextCursor || null;
        };
        const hasSelected = () => collected.some((item) => item.customerId === context.selectedId);

        // Phase 1: cover everything the operator had loaded (bounded by what they paged through).
        while (cursor && collected.length < context.loadedCount && isCurrent()) {
          await loadNext();
        }
        // Phase 2: the selected customer may have been pushed past the old boundary. Only keep
        // paging while it is demonstrably still in the queue; otherwise stop after one check.
        if (cursor && context.selectedId && !hasSelected() && isCurrent() && (await isInQueue(context.selectedId, statusFilter, signal))) {
          for (let extra = 0; extra < MAX_SELECTED_SEARCH_PAGES && cursor && !hasSelected() && isCurrent(); extra += 1) {
            await loadNext();
          }
        }

        const outcome = commitQueuePage({ items: collected, nextCursor: cursor }, request);
        if (outcome === 'date-rolled') {
          return refreshLoadedQueue(statusFilter, context);
        }
        applied = outcome === 'applied';
      } catch {
        // Aborted or failed: reported through the returned boolean.
      } finally {
        if (requestGenerationRef.current === request.generation) {
          setBackgroundRefreshing(false);
        }
      }
      return applied;
    },
    [beginQueueRequest, commitQueuePage]
  );

  // Reload queue when workspace or filter changes
  useEffect(() => {
    replaceQueue(activeFilter === 'OVERDUE' ? 'OVERDUE' : undefined);
    return () => {
      if (queueAbortControllerRef.current) {
        queueAbortControllerRef.current.abort();
        queueAbortControllerRef.current = null;
      }
      if (loadMoreAbortControllerRef.current) {
        loadMoreAbortControllerRef.current.abort();
        loadMoreAbortControllerRef.current = null;
      }
    };
  }, [activeWorkspace?.tenantId, activeFilter, replaceQueue]);

  // Refresh queue when tenant-local date changes (across midnight or on tab refocus)
  useEffect(() => {
    const checkTenantDateChange = () => {
      const currentDate = tenantTimeZoneRef.current
        ? getCalendarDateInTimeZone(0, tenantTimeZoneRef.current)
        : null;
      if (currentDate && lastFetchedTenantDateRef.current && currentDate !== lastFetchedTenantDateRef.current) {
        lastFetchedTenantDateRef.current = currentDate;
        replaceQueue(activeFilter === 'OVERDUE' ? 'OVERDUE' : undefined);
      }
    };

    const handleFocus = () => {
      checkTenantDateChange();
    };

    const handleVisibilityChange = () => {
      if (document.visibilityState === 'visible') {
        checkTenantDateChange();
      }
    };

    window.addEventListener('focus', handleFocus);
    document.addEventListener('visibilitychange', handleVisibilityChange);
    const interval = setInterval(checkTenantDateChange, 30000);

    return () => {
      window.removeEventListener('focus', handleFocus);
      document.removeEventListener('visibilitychange', handleVisibilityChange);
      clearInterval(interval);
    };
  }, [activeFilter, replaceQueue]);

  const handleLoadMore = async (source: LoadMoreSource) => {
    if (!nextCursor || loadingMore || backgroundRefreshing) return;
    const activator = loadMoreButtonsRef.current[source];
    loadMoreFocusRef.current =
      activator !== null && document.activeElement === activator ? { source, newIds: [], armed: false } : null;
    const currentGeneration = requestGenerationRef.current;
    const currentFilter = activeFilter;
    const controller = new AbortController();
    loadMoreAbortControllerRef.current = controller;
    setLoadingMore(true);
    try {
      const page = await followUpApi.getFollowUpQueue(
        {
          status: currentFilter === 'OVERDUE' ? 'OVERDUE' : undefined,
          cursor: nextCursor,
          limit: 50
        },
        controller.signal
      );
      if (requestGenerationRef.current === currentGeneration && activeFilter === currentFilter) {
        if (loadMoreFocusRef.current) {
          loadMoreFocusRef.current.newIds = (page.items || []).map((item) => item.customerId);
        }
        setItems((prev) => [...prev, ...(page.items || [])]);
        setNextCursor(page.nextCursor || null);
      }
    } catch (err) {
      if (err instanceof Error && err.name === 'AbortError') {
        loadMoreFocusRef.current = null;
        return;
      }
      if (requestGenerationRef.current === currentGeneration) {
        setError(err instanceof Error ? err.message : 'Error al cargar más seguimientos.');
      }
    } finally {
      if (requestGenerationRef.current === currentGeneration) {
        setLoadingMore(false);
      } else {
        loadMoreFocusRef.current = null;
      }
    }
  };

  // Filter items by search query across currently loaded pages
  const isSearchActive = searchQuery.trim().length > 0;
  const filteredItems = useMemo(() => {
    if (!isSearchActive) return items;
    const q = searchQuery.toLowerCase().trim();
    return items.filter(
      (item) =>
        item.displayName.toLowerCase().includes(q) ||
        (item.primaryPhone && item.primaryPhone.includes(q))
    );
  }, [items, searchQuery, isSearchActive]);

  // Synchronize card selection with filtered items on desktop. This is the only desktop
  // auto-selection; a layout effect so a newly applied queue never paints without its detail.
  useLayoutEffect(() => {
    if (isMobile) return;
    if (filteredItems.length > 0) {
      if (!selectedCustomerId || !filteredItems.some((i) => i.customerId === selectedCustomerId)) {
        setSelectedCustomerId(filteredItems[0].customerId);
      }
    } else {
      setSelectedCustomerId(null);
    }
  }, [filteredItems, selectedCustomerId, isMobile]);

  // Selected item reference scoped to filteredItems
  const selectedItem = useMemo(() => {
    if (!selectedCustomerId) return null;
    return filteredItems.find((i) => i.customerId === selectedCustomerId) || null;
  }, [filteredItems, selectedCustomerId]);

  // Stable so the memoized cards do not re-render while hidden behind the mobile detail.
  const handleSelectCard = useCallback((customerId: string) => {
    // A notice about the previous customer must not follow the operator to another one.
    setConflictNotice(null);
    setSelectedCustomerId(customerId);
  }, []);

  // Mobile focus management: the queue is hidden while a detail is open, so focus follows the
  // operator into the detail and returns to the customer's card when they go back to the list.
  const queueColumnRef = useRef<HTMLDivElement>(null);
  const detailRegionRef = useRef<HTMLDivElement>(null);
  const returnFocusCustomerIdRef = useRef<string | null>(null);
  // Whether focus was last inside the detail; removing the focused node keeps it set.
  const focusInDetailRef = useRef(false);

  const handleBackToList = useCallback(() => {
    setSelectedCustomerId((prevId) => {
      returnFocusCustomerIdRef.current = prevId;
      return null;
    });
  }, []);

  const selectedItemId = selectedItem?.customerId ?? null;
  useEffect(() => {
    if (!isMobile) return;
    if (selectedItemId) {
      const active = document.activeElement;
      if (!active || active === document.body || queueColumnRef.current?.contains(active)) {
        detailRegionRef.current?.focus();
      }
      return;
    }
    const returnId = returnFocusCustomerIdRef.current;
    returnFocusCustomerIdRef.current = null;
    if (returnId) {
      queueColumnRef.current
        ?.querySelector<HTMLElement>(`[data-customer-id="${CSS.escape(returnId)}"]`)
        ?.focus();
    }
  }, [isMobile, selectedItemId]);

  // When the detail holding focus is replaced or removed (a queue refresh or disposition took the
  // customer out of the queue), focus would fall to the body: move it to the new customer's
  // detail, or to the first card when no customer is shown. Runs after the mobile effect above,
  // so returning to the operator's card from "Volver" still wins.
  useEffect(() => {
    if (!focusInDetailRef.current) return;
    if (!isFocusLost()) {
      // e.g. "Volver" already returned focus to the card: the detail no longer holds it.
      if (!detailRegionRef.current?.contains(document.activeElement)) focusInDetailRef.current = false;
      return;
    }
    if (selectedItemId) {
      detailRegionRef.current?.focus();
      return;
    }
    // On desktop the layout effect auto-selects the first remaining customer on the next render;
    // wait for it so focus lands in that customer's detail.
    if (!isMobile && filteredItems.length > 0) return;
    focusInDetailRef.current = false;
    const firstCard = queueColumnRef.current?.querySelector<HTMLElement>('[data-customer-id]');
    (firstCard ?? searchInputRef.current)?.focus();
  }, [isMobile, selectedItemId, filteredItems]);

  // Restore focus after a page loaded from a focused "Cargar más": stay on that button while
  // pages remain (it keeps focus while loading, see Button), else go to the first newly loaded visible card, else back to the search box
  // (or the last card). Focus the operator moved elsewhere meanwhile is kept.
  // Only a commit that shows the load arms the intent, so an effect still pending from a render
  // before the click (e.g. a background refresh) cannot consume it while the button keeps focus.
  useEffect(() => {
    const pending = loadMoreFocusRef.current;
    if (loadingMore) {
      if (pending) pending.armed = true;
      return;
    }
    if (!pending?.armed) return;
    loadMoreFocusRef.current = null;
    if (!isFocusLost()) return;
    if (error) {
      // A failed page replaces the queue with the error view.
      retryButtonRef.current?.focus();
      return;
    }
    const button = loadMoreButtonsRef.current[pending.source];
    if (button && !button.disabled) {
      button.focus();
      return;
    }
    const visibleIds = new Set(filteredItems.map((item) => item.customerId));
    const targetId =
      pending.newIds.find((id) => visibleIds.has(id)) ??
      (isSearchActive ? undefined : filteredItems[filteredItems.length - 1]?.customerId);
    const card = targetId
      ? queueColumnRef.current?.querySelector<HTMLElement>(`[data-customer-id="${CSS.escape(targetId)}"]`)
      : null;
    (card ?? searchInputRef.current)?.focus();
  }, [loadingMore, filteredItems, isSearchActive, error]);

  // Stats calculation
  const dueTodayCount = items.filter((i) => i.status === 'DUE').length;
  const overdueCount = items.filter((i) => i.status === 'OVERDUE').length;

  const selectedName = selectedItem?.displayName;
  const refreshQueue = useCallback(
    async (reason?: QueueRefreshReason) => {
      const refreshed = await refreshLoadedQueue(activeFilter === 'OVERDUE' ? 'OVERDUE' : undefined, {
        loadedCount: items.length,
        selectedId: selectedCustomerId
      });
      // Only claim the list was updated when it really was.
      if (refreshed && reason === 'ineligible') {
        setConflictNotice(`${selectedName ?? 'El cliente'} ya no es elegible para seguimiento. La lista se ha actualizado.`);
      }
      return refreshed;
    },
    [refreshLoadedQueue, activeFilter, items.length, selectedCustomerId, selectedName]
  );

  // Disposition handlers
  const handleRecordManualFollowUp = async (notes: string | undefined, idempotencyKey: string) => {
    if (!selectedItem) return;
    setConflictNotice(null);
    try {
      // Fetch latest policy to ensure fresh numeric ETag
      const { version } = await followUpApi.getCustomerFollowUpPolicy(selectedItem.customerId);
      await followUpApi.recordManualFollowUp(selectedItem.customerId, version, idempotencyKey, notes);

      // Refresh queue after success
      await replaceQueue(activeFilter === 'OVERDUE' ? 'OVERDUE' : undefined);
    } catch (err) {
      if (err instanceof ApiError && err.status === 409) {
        await replaceQueue(activeFilter === 'OVERDUE' ? 'OVERDUE' : undefined);
        setConflictNotice(
          'El estado del cliente cambió o ya no es elegible para seguimiento. La lista se ha actualizado.'
        );
      }
      throw err;
    }
  };

  const handleSnooze = async (until: string) => {
    if (!selectedItem) return;
    setConflictNotice(null);
    try {
      const { version } = await followUpApi.getCustomerFollowUpPolicy(selectedItem.customerId);
      await followUpApi.snoozeFollowUp(selectedItem.customerId, until, version);

      // Refresh queue after success
      await replaceQueue(activeFilter === 'OVERDUE' ? 'OVERDUE' : undefined);
    } catch (err) {
      if (err instanceof ApiError && err.status === 409) {
        await replaceQueue(activeFilter === 'OVERDUE' ? 'OVERDUE' : undefined);
        setConflictNotice(
          'El estado del cliente cambió o no puede posponerse en este momento. La lista se ha actualizado.'
        );
      }
      throw err;
    }
  };

  const handleDismiss = async (notes: string | undefined, idempotencyKey: string) => {
    if (!selectedItem) return;
    setConflictNotice(null);
    try {
      const { version } = await followUpApi.getCustomerFollowUpPolicy(selectedItem.customerId);
      await followUpApi.dismissFollowUp(selectedItem.customerId, version, idempotencyKey, notes);

      // Refresh queue after success
      await replaceQueue(activeFilter === 'OVERDUE' ? 'OVERDUE' : undefined);
    } catch (err) {
      if (err instanceof ApiError && err.status === 409) {
        await replaceQueue(activeFilter === 'OVERDUE' ? 'OVERDUE' : undefined);
        setConflictNotice(
          'El estado del cliente cambió o ya no puede descartarse. La lista se ha actualizado.'
        );
      }
      throw err;
    }
  };

  return (
    <div
      style={{
        display: 'flex',
        flexDirection: 'column',
        gap: 'var(--space-24)',
        backgroundColor: isMobile ? 'var(--color-canvas-mobile)' : 'var(--color-canvas-desktop)',
        minHeight: '100%'
      }}
    >
      {/* Page Header */}
      {(!isMobile || !selectedItem) && (
        <div
          style={{
            display: 'flex',
            flexDirection: isMobile ? 'column' : 'row',
            justifyContent: 'space-between',
            alignItems: isMobile ? 'flex-start' : 'flex-end',
            gap: 'var(--space-16)'
          }}
        >
          <div>
            <div style={{ display: 'flex', alignItems: 'center', gap: '6px', marginBottom: '4px' }}>
              <span
                style={{
                  fontSize: 'var(--font-size-meta)',
                  fontWeight: 600,
                  color: 'var(--color-brand)',
                  textTransform: 'uppercase',
                  letterSpacing: '0.04em'
                }}
              >
                Gestión de relaciones
              </span>
              <span style={{ width: '4px', height: '4px', borderRadius: '50%', backgroundColor: 'var(--color-outline)' }} />
              <span style={{ fontSize: 'var(--font-size-meta)', color: 'var(--color-text-muted)' }}>
                Ciclo de atención
              </span>
            </div>
            <h1
              style={{
                fontSize: 'var(--font-size-display)',
                fontWeight: 600,
                color: 'var(--color-text-main)',
                margin: 0,
                letterSpacing: '-0.02em'
              }}
            >
              Seguimientos
            </h1>
            <p style={{ fontSize: 'var(--font-size-secondary)', color: 'var(--color-text-muted)', margin: '4px 0 0' }}>
              Ten presente a quién contactar y por qué.
            </p>
          </div>

          {/* Quick Stats Strip */}
          <div style={{ display: 'flex', alignItems: 'center', gap: 'var(--space-12)', flexWrap: 'wrap' }}>
            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                gap: 'var(--space-8)',
                padding: 'var(--space-8) var(--space-12)',
                borderRadius: 'var(--radius-lg)',
                backgroundColor: 'var(--color-surface-container)',
                border: '1px solid var(--color-outline-subtle)'
              }}
            >
              <span className="material-symbols-outlined" aria-hidden="true" style={{ fontSize: '20px', color: 'var(--color-primary)' }}>
                calendar_today
              </span>
              <div style={{ display: 'flex', flexDirection: 'column' }}>
                <span style={{ fontSize: 'var(--font-size-meta)', color: 'var(--color-text-muted)' }}>
                  Contactos cargados para hoy
                </span>
                <span style={{ fontSize: 'var(--font-size-secondary)', fontWeight: 600, color: 'var(--color-text-main)' }}>
                  {dueTodayCount} {dueTodayCount === 1 ? 'programado' : 'programados'}{nextCursor ? ' (en lista)' : ''}
                </span>
              </div>
            </div>

            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                gap: 'var(--space-8)',
                padding: 'var(--space-8) var(--space-12)',
                borderRadius: 'var(--radius-lg)',
                backgroundColor: overdueCount > 0 ? 'var(--color-warning-bg)' : 'var(--color-bg-inset)',
                border: overdueCount > 0 ? '1px solid var(--color-warning-border)' : '1px solid var(--color-outline-subtle)'
              }}
            >
              <span
                className="material-symbols-outlined"
                aria-hidden="true"
                style={{
                  fontSize: '20px',
                  color: overdueCount > 0 ? 'var(--color-warning-text)' : 'var(--color-text-muted)'
                }}
              >
                priority_high
              </span>
              <div style={{ display: 'flex', flexDirection: 'column' }}>
                <span
                  style={{
                    fontSize: 'var(--font-size-meta)',
                    color: overdueCount > 0 ? 'var(--color-warning-text)' : 'var(--color-text-muted)'
                  }}
                >
                  Cargados con retraso
                </span>
                <span
                  style={{
                    fontSize: 'var(--font-size-secondary)',
                    fontWeight: 600,
                    color: overdueCount > 0 ? 'var(--color-warning-text)' : 'var(--color-text-main)'
                  }}
                >
                  {overdueCount} con retraso{nextCursor ? ' (en lista)' : ''}
                </span>
              </div>
            </div>
          </div>
        </div>
      )}

      {/* Policy Error Notification */}
      {policyError && (
        <div
          role="alert"
          style={{
            padding: 'var(--space-12) var(--space-16)',
            backgroundColor: 'var(--color-warning-bg)',
            color: 'var(--color-warning-text)',
            borderRadius: 'var(--radius-md)',
            border: '1px solid var(--color-warning-border)',
            fontSize: 'var(--font-size-secondary)',
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
            gap: 'var(--space-12)'
          }}
        >
          <span>
            No se pudo obtener la zona horaria del espacio comercial. Algunas acciones como postergar requieren conocer la zona horaria.
          </span>
          <Button
            type="button"
            variant="secondary"
            onClick={retryPolicy}
            isLoading={isPolicyLoading}
            aria-label="Reintentar cargar política"
          >
            Reintentar
          </Button>
        </div>
      )}

      {/* Conflict / Stale Candidate Notification */}
      {conflictNotice && (
        <div
          role="alert"
          style={{
            padding: 'var(--space-12) var(--space-16)',
            backgroundColor: 'var(--color-warning-bg)',
            color: 'var(--color-warning-text)',
            borderRadius: 'var(--radius-md)',
            border: '1px solid var(--color-warning-border)',
            fontSize: 'var(--font-size-secondary)',
            display: 'flex',
            alignItems: 'center',
            gap: 'var(--space-8)'
          }}
        >
          <span className="material-symbols-outlined" aria-hidden="true" style={{ fontSize: '20px' }}>
            warning
          </span>
          <span>{conflictNotice}</span>
        </div>
      )}

      {/* Toolbar: Status Filter Pills + Search */}
      {(!isMobile || !selectedItem) && (
        <div
          style={{
            display: 'flex',
            flexDirection: isMobile ? 'column' : 'row',
            justifyContent: 'space-between',
            alignItems: isMobile ? 'stretch' : 'center',
            gap: 'var(--space-12)'
          }}
        >
          {/* Segmented Filter Pills */}
          <div
            role="group"
            aria-label="Filtros de estado de seguimiento"
            style={{
              display: 'flex',
              alignItems: 'center',
              gap: 'var(--space-4)',
              backgroundColor: 'var(--color-surface-container)',
              padding: '4px',
              borderRadius: 'var(--radius-lg)'
            }}
          >
            <button
              type="button"
              aria-pressed={activeFilter === 'ALL'}
              onClick={() => {
                setConflictNotice(null);
                setActiveFilter('ALL');
              }}
              className="interactive-target"
              style={{
                display: 'inline-flex',
                alignItems: 'center',
                gap: '6px',
                padding: '6px 14px',
                borderRadius: 'var(--radius-md)',
                border: activeFilter === 'ALL' ? '1px solid var(--color-outline)' : 'none',
                backgroundColor: activeFilter === 'ALL' ? 'var(--color-surface)' : 'transparent',
                color: activeFilter === 'ALL' ? 'var(--color-primary)' : 'var(--color-text-muted)',
                fontWeight: activeFilter === 'ALL' ? 600 : 500,
                fontSize: 'var(--font-size-secondary)',
                cursor: 'pointer',
                minHeight: '44px'
              }}
            >
              <span>Pendientes</span>
              <span
                style={{
                  padding: '1px 6px',
                  borderRadius: 'var(--radius-full)',
                  backgroundColor: 'var(--color-surface-container-low)',
                  color: 'var(--color-brand)',
                  fontSize: 'var(--font-size-meta)',
                  fontWeight: 600
                }}
              >
                {items.length}
              </span>
            </button>

            <button
              type="button"
              aria-pressed={activeFilter === 'OVERDUE'}
              onClick={() => {
                setConflictNotice(null);
                setActiveFilter('OVERDUE');
              }}
              className="interactive-target"
              style={{
                display: 'inline-flex',
                alignItems: 'center',
                gap: '6px',
                padding: '6px 14px',
                borderRadius: 'var(--radius-md)',
                border: activeFilter === 'OVERDUE' ? '1px solid var(--color-warning-border)' : 'none',
                backgroundColor: activeFilter === 'OVERDUE' ? 'var(--color-surface)' : 'transparent',
                color: activeFilter === 'OVERDUE' ? 'var(--color-warning-text)' : 'var(--color-text-muted)',
                fontWeight: activeFilter === 'OVERDUE' ? 600 : 500,
                fontSize: 'var(--font-size-secondary)',
                cursor: 'pointer',
                minHeight: '44px'
              }}
            >
              <span>Vencidos</span>
              <span
                style={{
                  padding: '1px 6px',
                  borderRadius: 'var(--radius-full)',
                  backgroundColor: 'var(--color-warning-bg)',
                  color: 'var(--color-warning-text)',
                  border: '1px solid var(--color-warning-border)',
                  fontSize: 'var(--font-size-meta)',
                  fontWeight: 600
                }}
              >
                {overdueCount}
              </span>
            </button>
          </div>

          {/* Search Input Bar */}
          <div style={{ width: isMobile ? '100%' : '360px' }}>
            <label htmlFor="followup-search-input" className="sr-only">
              Buscar seguimientos por nombre o teléfono
            </label>
            {/* Positioning context holds only the input so the icon stays centered when the helper row renders below. */}
            <div style={{ position: 'relative' }}>
              <span
                className="material-symbols-outlined"
                aria-hidden="true"
                style={{
                  position: 'absolute',
                  left: '12px',
                  top: '50%',
                  transform: 'translateY(-50%)',
                  fontSize: '20px',
                  color: 'var(--color-text-muted)',
                  pointerEvents: 'none'
                }}
              >
                search
              </span>
              <input
                id="followup-search-input"
                ref={searchInputRef}
                type="search"
                value={searchQuery}
                onChange={(e) => {
                  setConflictNotice(null);
                  setSearchQuery(e.target.value);
                }}
                placeholder="Buscar por nombre o teléfono..."
                style={{
                  display: 'block',
                  width: '100%',
                  height: '44px',
                  paddingLeft: '40px',
                  paddingRight: '12px',
                  borderRadius: 'var(--radius-md)',
                  border: '1px solid var(--color-outline)',
                  backgroundColor: 'var(--color-surface)',
                  color: 'var(--color-text-main)',
                  fontSize: 'var(--font-size-secondary)',
                  fontFamily: 'inherit'
                }}
              />
            </div>
            {isSearchActive && nextCursor && (
              <div
                style={{
                  display: 'flex',
                  justifyContent: 'space-between',
                  alignItems: 'center',
                  fontSize: 'var(--font-size-meta)',
                  color: 'var(--color-text-muted)',
                  marginTop: '4px'
                }}
              >
                <span>Buscando en {items.length} cargados</span>
                <button
                  ref={(element) => {
                    loadMoreButtonsRef.current.search = element;
                  }}
                  type="button"
                  onClick={() => void handleLoadMore('search')}
                  // Stays focusable while its page loads; disabled would drop focus to the body.
                  aria-disabled={loadingMore || undefined}
                  aria-busy={loadingMore || undefined}
                  disabled={backgroundRefreshing}
                  style={{
                    background: 'none',
                    border: 'none',
                    color: 'var(--color-brand)',
                    cursor: 'pointer',
                    padding: 0,
                    textDecoration: 'underline',
                    fontSize: 'var(--font-size-meta)'
                  }}
                >
                  {loadingMore ? 'Cargando...' : 'Cargar más páginas'}
                </button>
              </div>
            )}
          </div>
        </div>
      )}

      {/* Main Content Area */}
      {loading ? (
        <div
          role="status"
          aria-live="polite"
          style={{
            display: 'flex',
            flexDirection: 'column',
            alignItems: 'center',
            justifyContent: 'center',
            padding: 'var(--space-32)',
            gap: 'var(--space-12)',
            color: 'var(--color-brand)'
          }}
        >
          <span className="material-symbols-outlined" aria-hidden="true" style={{ fontSize: '32px', animation: 'spin 1s linear infinite' }}>
            progress_activity
          </span>
          <span style={{ fontSize: 'var(--font-size-secondary)', fontWeight: 500 }}>
            Cargando seguimientos...
          </span>
        </div>
      ) : error ? (
        <div
          role="alert"
          style={{
            padding: 'var(--space-24)',
            backgroundColor: 'var(--color-surface)',
            border: '1px solid var(--color-error-border)',
            borderRadius: 'var(--radius-lg)',
            textAlign: 'center',
            display: 'flex',
            flexDirection: 'column',
            alignItems: 'center',
            gap: 'var(--space-12)'
          }}
        >
          <span className="material-symbols-outlined" aria-hidden="true" style={{ fontSize: '32px', color: 'var(--color-error-text)' }}>
            error
          </span>
          <div>
            <h2 style={{ fontSize: 'var(--font-size-component-heading)', margin: '0 0 4px', color: 'var(--color-text-main)' }}>
              No se pudieron cargar los seguimientos
            </h2>
            <p style={{ fontSize: 'var(--font-size-secondary)', color: 'var(--color-text-muted)', margin: 0 }}>
              {error}
            </p>
          </div>
          <Button
            ref={retryButtonRef}
            type="button"
            variant="primary"
            onClick={() => replaceQueue(activeFilter === 'OVERDUE' ? 'OVERDUE' : undefined)}
          >
            Reintentar
          </Button>
        </div>
      ) : filteredItems.length === 0 ? (
        /* Empty State */
        <div
          style={{
            padding: 'var(--space-32)',
            backgroundColor: 'var(--color-surface)',
            border: '1px solid var(--color-outline)',
            borderRadius: 'var(--radius-lg)',
            textAlign: 'center',
            display: 'flex',
            flexDirection: 'column',
            alignItems: 'center',
            gap: 'var(--space-12)'
          }}
        >
          <span
            className="material-symbols-outlined"
            aria-hidden="true"
            style={{ fontSize: '40px', color: 'var(--color-primary)' }}
          >
            check_circle
          </span>
          <div>
            <h2 style={{ fontSize: 'var(--font-size-section-heading)', margin: '0 0 4px', color: 'var(--color-text-main)' }}>
              {searchQuery.trim() ? 'Sin resultados en los seguimientos cargados' : 'No hay seguimientos pendientes'}
            </h2>
            <p style={{ fontSize: 'var(--font-size-secondary)', color: 'var(--color-text-muted)', margin: 0 }}>
              {searchQuery.trim()
                ? nextCursor
                  ? `No se encontraron coincidencias para "${searchQuery}" en los ${items.length} seguimientos cargados actualmente.`
                  : `No se encontraron resultados para "${searchQuery}".`
                : '¡Todo al día! No hay clientes que requieran atención en este momento.'}
            </p>
            {searchQuery.trim() && nextCursor && (
              <div style={{ marginTop: 'var(--space-16)', display: 'flex', gap: 'var(--space-12)', justifyContent: 'center' }}>
                <Button
                  ref={(element) => {
                    loadMoreButtonsRef.current.empty = element;
                  }}
                  type="button"
                  variant="secondary"
                  onClick={() => void handleLoadMore('empty')}
                  isLoading={loadingMore}
                  disabled={backgroundRefreshing}
                >
                  Cargar más seguimientos
                </Button>
                <Button
                  type="button"
                  variant="ghost"
                  onClick={() => {
                    setConflictNotice(null);
                    setSearchQuery('');
                  }}
                >
                  Limpiar búsqueda
                </Button>
              </div>
            )}
          </div>
        </div>
      ) : (
        /* Desktop Split View or Mobile List Screen */
        <div className={`follow-up-queue-grid${isMobile ? ' follow-up-queue-grid--stacked' : ''}`}>
          {/* Left Column: Follow-up Queue Cards */}
          <div ref={queueColumnRef} className="follow-up-queue-column" hidden={isMobile && !!selectedItem}>
            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', padding: '0 4px' }}>
              <span
                style={{
                  fontSize: 'var(--font-size-meta)',
                  fontWeight: 600,
                  color: 'var(--color-text-muted)',
                  textTransform: 'uppercase',
                  letterSpacing: '0.04em'
                }}
              >
                Seguimientos priorizados
              </span>
              <span style={{ fontSize: 'var(--font-size-meta)', color: 'var(--color-text-muted)' }}>
                Orden por fecha sugerida
              </span>
            </div>

            <div style={{ display: 'flex', flexDirection: 'column', gap: 'var(--space-12)' }}>
              {filteredItems.map((item) => (
                <FollowUpCard
                  key={item.customerId}
                  item={item}
                  isSelected={selectedCustomerId === item.customerId}
                  onSelect={handleSelectCard}
                  timeZone={tenantTimeZone}
                />
              ))}
            </div>

            {/* Pagination Load More */}
            {nextCursor && (
              <div style={{ textAlign: 'center', marginTop: 'var(--space-8)' }}>
                <Button
                  ref={(element) => {
                    loadMoreButtonsRef.current.list = element;
                  }}
                  type="button"
                  variant="secondary"
                  onClick={() => void handleLoadMore('list')}
                  isLoading={loadingMore}
                  disabled={backgroundRefreshing}
                >
                  {isSearchActive ? 'Cargar más páginas y seguir buscando' : 'Cargar más seguimientos'}
                </Button>
              </div>
            )}
          </div>

          {/* Keep the detail in one stable tree across responsive layout changes. */}
          <div
            ref={detailRegionRef}
            className="follow-up-detail-region"
            tabIndex={-1}
            onFocus={() => {
              focusInDetailRef.current = true;
            }}
            onBlur={(event) => {
              const region = event.currentTarget;
              if (event.relatedTarget) {
                if (!region.contains(event.relatedTarget)) focusInDetailRef.current = false;
                return;
              }
              // No new target: either the focused node is being removed (keep the marker so focus
              // can be recovered) or the operator left it, e.g. clicking blank space or a button
              // that does not take focus (Safari). A node still attached after the event means
              // the operator left.
              const blurred = event.target;
              queueMicrotask(() => {
                if (blurred.isConnected && !region.contains(document.activeElement)) {
                  focusInDetailRef.current = false;
                }
              });
            }}
            role="region"
            aria-label={selectedItem ? `Detalle de ${selectedItem.displayName}` : 'Detalle de seguimiento'}
            hidden={isMobile && !selectedItem}
          >
            {selectedItem ? (
              <FollowUpDetail
                key={`${activeWorkspace?.tenantId ?? ''}:${selectedItem.customerId}`}
                item={selectedItem}
                isMobileView={isMobile}
                onBack={handleBackToList}
                timeZone={tenantTimeZone}
                onNavigateToCustomer={onNavigateToCustomer}
                onRecordManualFollowUp={handleRecordManualFollowUp}
                onSnooze={handleSnooze}
                onDismiss={handleDismiss}
                canWrite={canWrite}
                canUseAi={canUseAi}
                onRequestRefresh={refreshQueue}
              />
            ) : (
              <div
                style={{
                  backgroundColor: 'var(--color-surface)',
                  border: '1px solid var(--color-outline)',
                  borderRadius: 'var(--radius-lg)',
                  padding: 'var(--space-32)',
                  textAlign: 'center',
                  color: 'var(--color-text-muted)'
                }}
              >
                Selecciona un cliente de la lista para ver su detalle de seguimiento.
              </div>
            )}
          </div>
        </div>
      )}
    </div>
  );
};
