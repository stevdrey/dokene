// ABOUTME: Spanish copy and display rules for the operations dashboard: state labels, badge tones and number formats.
// ABOUTME: Every closed server value maps to text, so no state is shown by color alone.
import type { Backlog, CappedCount, LastRunState, MessagingProviderKey, ProviderHealthState } from '../types';

export type Tone = 'success' | 'warning' | 'error' | 'neutral';

export interface StateCopy {
  readonly label: string;
  readonly tone: Tone;
  readonly description: string;
}

export const COPY = {
  heading: 'Operación',
  intro:
    'Estado del procesamiento automático de seguimientos de este espacio de trabajo. Este panel es solo de lectura: no envía ni aprueba mensajes.',
  refresh: 'Actualizar',
  refreshing: 'Actualizando…',
  loading: 'Cargando el estado de la operación…',
  updatedAt: 'Actualizado a las',
  refreshed: 'Estado de la operación actualizado.',
  refreshFailedKeeping: 'No se pudo actualizar. Se muestran los datos anteriores.',
  forbidden: 'No tienes permiso para ver la operación de este espacio de trabajo.',
  rateLimited: 'Se consultó el estado demasiadas veces seguidas.',
  rateLimitedWait: (seconds: number) => `Espera ${seconds} s antes de volver a actualizar.`,
  rateLimitedWaitUnknown: 'Espera un momento antes de volver a actualizar.',
  sessionEnded: 'Tu sesión terminó. Inicia sesión de nuevo para ver la operación.',
  retry: 'Reintentar',
  sectionUnavailable: 'No disponible',
  sectionUnavailableDetail: 'No se pudo leer esta sección. Los demás datos siguen siendo válidos; intenta actualizar en unos momentos.',
  backlogHeading: 'Cola de seguimientos',
  backlogEmpty: 'No hay seguimientos en cola.',
  oldestDue: 'Espera del más antiguo listo',
  nothingDue: 'Nada listo para procesar',
  exhaustedNotice: (count: string) =>
    `${count} seguimiento(s) agotaron sus intentos y requieren revisión manual. No se reintentarán solos.`,
  retryNotice: (count: string) => `${count} seguimiento(s) esperan otro intento automático tras un fallo.`,
  expiredNotice: (count: string) =>
    `${count} seguimiento(s) quedaron con una reserva vencida; el sistema puede volver a tomarlos.`,
  cappedNote: 'Un valor con «+» supera el máximo que se cuenta; el total real es mayor.',
  lastRunHeading: 'Última ejecución del programador',
  lastRunPrivacy: 'La hora exacta no se muestra porque el programador es compartido entre espacios de trabajo.',
  providerHeading: 'Estado del proveedor de mensajería',
  // The stored time of the last recorded transition: an effective UNKNOWN read from a stale row keeps the earlier
  // time, so it is not necessarily when the shown state began.
  providerLastChange: 'Último cambio de estado registrado:'
} as const;

export const BACKLOG_ROWS: ReadonlyArray<{ key: Exclude<keyof Backlog, 'oldestDueAgeSeconds'>; label: string; hint: string }> = [
  { key: 'pending', label: 'Pendientes', hint: 'Esperan su primer intento.' },
  { key: 'due', label: 'Listos para procesar', hint: 'Pendientes o reintentos cuyo momento ya llegó.' },
  { key: 'claimed', label: 'En proceso', hint: 'Tomados por el procesamiento en este momento.' },
  { key: 'expiredClaims', label: 'Reservas vencidas', hint: 'En proceso, pero su reserva ya venció.' },
  { key: 'retry', label: 'En reintento', hint: 'Esperan otro intento tras un fallo.' },
  { key: 'exhausted', label: 'Agotados', hint: 'Sin intentos restantes; requieren revisión manual.' }
];

export const LAST_RUN_COPY: Record<LastRunState, StateCopy> = {
  // RAN may include a cut short tick or failed tenants (ADR 0042 §7), which the response withholds.
  OK: { label: 'Funcionando', tone: 'success', description: 'Se registró una ejecución reciente del programador.' },
  FAILED: {
    label: 'Con fallos',
    tone: 'error',
    description: 'La última ejecución registrada falló. El equipo técnico debe revisarla.'
  },
  STALE: {
    label: 'Sin actividad reciente',
    tone: 'warning',
    description: 'No se registra ninguna ejecución desde hace más de lo esperado; el procesamiento puede estar detenido.'
  },
  NEVER_RAN: { label: 'Nunca ejecutado', tone: 'neutral', description: 'Aún no se ha registrado ninguna ejecución.' },
  DISABLED: {
    label: 'Desactivado',
    tone: 'neutral',
    description:
      'El servidor que respondió no ejecuta el procesamiento automático y no hay ejecuciones recientes registradas.'
  }
};

export const PROVIDER_COPY: Record<ProviderHealthState, StateCopy> = {
  HEALTHY: { label: 'Operativo', tone: 'success', description: 'El proveedor responde con normalidad.' },
  DEGRADED: {
    label: 'Degradado',
    tone: 'warning',
    description: 'El proveedor responde con fallos intermitentes; los envíos pueden demorar.'
  },
  UNAVAILABLE: {
    label: 'No disponible',
    tone: 'error',
    // Mode neutral (ADR 0038): in observe mode nothing is refused, and in enforce mode recovery probes ride on eligible
    // sends, not on a background loop, so the copy promises neither a pause nor an automatic recheck.
    description:
      'El proveedor presenta problemas de disponibilidad. Los envíos pueden estar temporalmente restringidos según la configuración del servicio.'
  },
  UNKNOWN: {
    label: 'Desconocido',
    tone: 'neutral',
    description: 'No hay señales recientes del proveedor; su estado no se puede confirmar.'
  }
};

export const PROVIDER_NAMES: Record<MessagingProviderKey, string> = {
  META_WHATSAPP: 'WhatsApp (Meta)'
};

const NUMBER = new Intl.NumberFormat('es');

export function formatCount({ count, capped }: CappedCount): string {
  return capped ? `${NUMBER.format(count)}+` : NUMBER.format(count);
}

/** Two largest units only: "45 s", "5 min 40 s", "2 h 5 min", "1 d 2 h". */
export function formatAge(totalSeconds: number): string {
  const days = Math.floor(totalSeconds / 86_400);
  const hours = Math.floor((totalSeconds % 86_400) / 3_600);
  const minutes = Math.floor((totalSeconds % 3_600) / 60);
  const seconds = totalSeconds % 60;
  if (days > 0) return hours > 0 ? `${days} d ${hours} h` : `${days} d`;
  if (hours > 0) return minutes > 0 ? `${hours} h ${minutes} min` : `${hours} h`;
  if (minutes > 0) return seconds > 0 ? `${minutes} min ${seconds} s` : `${minutes} min`;
  return `${seconds} s`;
}

const DATE_TIME = new Intl.DateTimeFormat('es', { dateStyle: 'medium', timeStyle: 'short' });
const TIME = new Intl.DateTimeFormat('es', { timeStyle: 'medium' });

export function formatInstant(iso: string): string {
  return DATE_TIME.format(new Date(iso));
}

export function formatClock(date: Date): string {
  return TIME.format(date);
}
