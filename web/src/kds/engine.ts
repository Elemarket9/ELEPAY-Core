/**
 * Kitchen screen state, kept separate from the UI so it can be tested.
 *
 * The screen keeps working through internet drops:
 *  - tickets and the sync cursor are cached on the device, so a restarted tablet shows the last known orders;
 *  - bumps are applied on screen immediately and queued, then sent in order when the network is back;
 *  - every queued bump carries an action id and the status it expects to move from, so the server applies it
 *    at most once and never lets two screens skip a stage. When the server says another screen moved the
 *    ticket first, the server's version wins.
 */

import { config } from "../config";
import { ApiError } from "../api";

export type Status = "NEW" | "PREPARING" | "READY" | "SERVED" | "CANCELLED";
export const FLOW: Status[] = ["NEW", "PREPARING", "READY", "SERVED"];

export interface UrgencyThresholds {
  warningMinutes: number;
  criticalMinutes: number;
}

export const DEFAULT_URGENCY: UrgencyThresholds = {
  warningMinutes: config.kdsWarningMinutes,
  criticalMinutes: config.kdsCriticalMinutes,
};

export const KDS_CANCEL_REASONS = [
  "Out of stock",
  "Customer cancelled",
  "Duplicate order",
  "Wrong item",
  "Kitchen error",
  "Other",
] as const;

export type Lane = "NEW" | "COOKING" | "READY";
export const LANES: Lane[] = ["NEW", "COOKING", "READY"];

export interface Ticket {
  id: string; merchantId: string; orderId: string; tableId: string | null; tableNumber?: string | null; diningMode: string;
  serverName: string | null; status: Status; course: string; notes: string | null;
  createdAt: string; startedAt: string | null; readyAt: string | null; servedAt: string | null;
  ticketNumber: number | null; clientRef: string | null; cancelledAt: string | null; changeSeq: number;
  round?: number;
}

export interface Item {
  id: string; ticketId: string; orderItemId: string | null; itemName: string; quantity: number;
  modifiers: string | null; course: string; itemStatus: Status; stationId: string | null;
  autoReady?: boolean;
}

export interface TicketView { ticket: Ticket; items: Item[] }

export interface PrintFailure { id: string; stationName: string; ticketId: string; lastError: string | null; createdAt: string }

export interface SyncResult {
  cursor: number; hasMore: boolean; serverTime: string; tickets: TicketView[]; printerFailures: PrintFailure[];
  urgencyThresholds?: UrgencyThresholds | null;
}

export interface BumpResult { view: TicketView; applied: boolean; reason: string | null }

export type ActionKind = "advance" | "cancel";

export interface QueuedAction {
  actionId: string; kind: ActionKind; ticketId: string; stationId: string | null;
  from: Status | null; reason: string | null; queuedAt: number;
}

export interface KdsState {
  cursor: number;
  tickets: Record<string, TicketView>;
  /** Last server view before replaying local actions, only for tickets with pending work. */
  confirmed?: Record<string, TicketView>;
  queue: QueuedAction[];
  lastSyncAt: number | null;
  printerFailures: PrintFailure[];
  urgencyThresholds?: UrgencyThresholds;
}

export const emptyState = (): KdsState => ({
  cursor: 0, tickets: {}, confirmed: {}, queue: [], lastSyncAt: null, printerFailures: [],
  urgencyThresholds: { ...DEFAULT_URGENCY },
});

const LIVE = (s: Status) => s !== "SERVED" && s !== "CANCELLED";

/** Status of a ticket as one station sees it: its slowest live item; the whole ticket when no station is chosen. */
export function stationStatus(view: TicketView, stationId: string | null): Status {
  if (!LIVE(view.ticket.status)) return view.ticket.status;
  if (!stationId) return view.ticket.status;
  const mine = view.items.filter((i) => (i.stationId === stationId || i.stationId === null) && i.itemStatus !== "CANCELLED");
  if (mine.length === 0) return "CANCELLED";
  return FLOW[Math.min(...mine.map((i) => FLOW.indexOf(i.itemStatus)))];
}

export function nextStatus(s: Status): Status | null {
  const i = FLOW.indexOf(s);
  return i < 0 || i === FLOW.length - 1 ? null : FLOW[i + 1];
}

/** What a bump does locally, before the server confirms. Mirrors the server's rules. */
export function applyLocally(view: TicketView, a: QueuedAction): TicketView {
  if (a.kind === "cancel") {
    if (!LIVE(view.ticket.status)) return view;
    return {
      ticket: { ...view.ticket, status: "CANCELLED", cancelledAt: new Date(a.queuedAt).toISOString() },
      items: view.items.map((i) => (i.itemStatus === "SERVED" ? i : { ...i, itemStatus: "CANCELLED" })),
    };
  }
  const from = a.from!;
  const to = nextStatus(from);
  if (!to) return view;
  if (!a.stationId) {
    if (view.ticket.status !== from) return view;
    const rank = FLOW.indexOf(to);
    return {
      ticket: { ...view.ticket, status: to },
      items: view.items.map((i) => (FLOW.indexOf(i.itemStatus) >= 0 && FLOW.indexOf(i.itemStatus) < rank ? { ...i, itemStatus: to } : i)),
    };
  }
  const items = view.items.map((i) =>
    (i.stationId === a.stationId || i.stationId === null) && i.itemStatus === from ? { ...i, itemStatus: to } : i);
  const live = items.filter((i) => i.itemStatus !== "CANCELLED");
  let status = view.ticket.status;
  if (live.length && FLOW.includes(status)) {
    const slowest = Math.min(...live.map((i) => FLOW.indexOf(i.itemStatus)));
    const started = live.some((i) => FLOW.indexOf(i.itemStatus) >= 1);
    const target = FLOW[Math.max(slowest, started ? 1 : 0)];
    if (FLOW.indexOf(target) > FLOW.indexOf(status)) status = target;
  }
  return { ticket: { ...view.ticket, status }, items };
}

function enqueue(state: KdsState, action: QueuedAction): KdsState {
  const id = action.ticketId;
  const view = state.tickets[id];
  const confirmed = state.queue.some((a) => a.ticketId === id)
    ? state.confirmed
    : { ...state.confirmed, [id]: view };
  return {
    ...state, confirmed, queue: [...state.queue, action],
    tickets: { ...state.tickets, [id]: applyLocally(view, action) },
  };
}

/** A tap on the bump button: queue the action and show its effect at once. */
export function bump(state: KdsState, ticketId: string, stationId: string | null, actionId: string, now = Date.now()): KdsState {
  const view = state.tickets[ticketId];
  if (!view) return state;
  const from = stationStatus(view, stationId);
  if (!nextStatus(from) || from === "CANCELLED") return state;
  const action: QueuedAction = { actionId, kind: "advance", ticketId, stationId, from, reason: null, queuedAt: now };
  return enqueue(state, action);
}

export function cancel(state: KdsState, ticketId: string, reason: string | null, actionId: string, now = Date.now()): KdsState {
  const view = state.tickets[ticketId];
  if (!view || !LIVE(view.ticket.status)) return state;
  const action: QueuedAction = { actionId, kind: "cancel", ticketId, stationId: null, from: null, reason, queuedAt: now };
  return enqueue(state, action);
}

/** Server snapshot for a ticket, with this screen's still-unsent actions replayed on top. */
function withPending(server: TicketView, queue: QueuedAction[]): TicketView {
  return queue.filter((a) => a.ticketId === server.ticket.id).reduce(applyLocally, server);
}

/** Merge a sync page. Server snapshots win, except that unsent local bumps stay visible until they are sent. */
export function applySync(state: KdsState, result: SyncResult, now = Date.now()): { state: KdsState; arrived: string[] } {
  const tickets = { ...state.tickets };
  const confirmed = { ...state.confirmed };
  const arrived: string[] = [];
  for (const v of result.tickets) {
    const known = confirmed[v.ticket.id] ?? tickets[v.ticket.id];
    if (known && known.ticket.changeSeq > v.ticket.changeSeq) continue;
    if (!known && v.ticket.status === "NEW") arrived.push(v.ticket.id);
    if (state.queue.some((a) => a.ticketId === v.ticket.id)) confirmed[v.ticket.id] = v;
    tickets[v.ticket.id] = withPending(v, state.queue);
  }
  const thresholds =
    result.urgencyThresholds &&
    result.urgencyThresholds.warningMinutes > 0 &&
    result.urgencyThresholds.criticalMinutes > result.urgencyThresholds.warningMinutes
      ? result.urgencyThresholds
      : (state.urgencyThresholds ?? { ...DEFAULT_URGENCY });
  return {
    state: {
      ...state,
      tickets: prune(tickets, now, confirmed),
      confirmed,
      cursor: Math.max(state.cursor, result.cursor),
      lastSyncAt: now,
      printerFailures: result.printerFailures,
      urgencyThresholds: thresholds,
    },
    arrived,
  };
}

/** Whether a failed update is definitive rather than a retryable interruption. */
export function isPermanentActionFailure(e: unknown): e is ApiError {
  return e instanceof ApiError && e.status >= 400 && e.status < 500 && e.status !== 401 && e.status !== 408 && e.status !== 429;
}

/** Rebuild from the newest server view even on refusal: an unchanged ticket need not appear in another sync. */
export function settle(state: KdsState, actionId: string, result: BumpResult | null): KdsState {
  const action = state.queue.find((a) => a.actionId === actionId);
  if (!action) return state;
  const id = action.ticketId;
  const queue = state.queue.filter((a) => a.actionId !== actionId);
  const confirmed = { ...state.confirmed };
  const previous = confirmed[id];
  const server = result && (!previous || result.view.ticket.changeSeq >= previous.ticket.changeSeq)
    ? result.view : previous;
  // A legacy cache may have no last confirmed snapshot. The full sync returns open tickets only,
  // so a refused optimistic view cannot be left visible if the ticket is no longer open.
  if (!server) {
    const tickets = { ...state.tickets };
    delete tickets[id];
    return { ...state, queue, tickets, cursor: 0 };
  }
  if (queue.some((a) => a.ticketId === id)) confirmed[id] = server;
  else delete confirmed[id];
  return { ...state, queue, confirmed, tickets: { ...state.tickets, [id]: withPending(server, queue) } };
}

/** Reconcile an action only when the response supplies its server outcome. */
export function settleAcknowledgedAction(state: KdsState, actionId: string, result: BumpResult | null): KdsState {
  // An empty or partial success response is not the same as an explicit rejection. Keep the
  // original queued action and id so the caller can retry through the existing backoff.
  if (!result?.view?.ticket || !Array.isArray(result.view.items) || typeof result.applied !== "boolean") {
    throw new Error("Kitchen update acknowledgement unavailable.");
  }
  return settle(state, actionId, result);
}

/** Finished tickets stay briefly (so a mistaken bump can be seen) and are then dropped from the device. */
const KEEP_FINISHED_MS = config.kdsKeepFinishedMs;
function prune(tickets: Record<string, TicketView>, now: number, confirmed: Record<string, TicketView>): Record<string, TicketView> {
  const out: Record<string, TicketView> = {};
  for (const [id, v] of Object.entries(tickets)) {
    const t = v.ticket;
    const doneAt = t.servedAt ?? t.cancelledAt;
    if (!confirmed[id] && !LIVE(t.status) && doneAt && now - Date.parse(doneAt) > KEEP_FINISHED_MS) continue;
    out[id] = v;
  }
  return out;
}

/** True when a station has at least one auto-ready item sitting at READY awaiting pickup/serve. */
export function hasAutoReadyAtStation(view: TicketView, stationId: string | null): boolean {
  if (!stationId) return false;
  return view.items.some(
    (i) =>
      (i.stationId === stationId || i.stationId === null) &&
      i.itemStatus === "READY" &&
      Boolean(i.autoReady),
  );
}

/** Tickets a screen should show, oldest first. Expo (no station) also shows READY tickets awaiting pickup; station screens show auto-ready READY items. */
export function visible(state: KdsState, stationId: string | null): TicketView[] {
  return Object.values(state.tickets)
    .filter((v) => {
      const s = stationStatus(v, stationId);
      if (!LIVE(s)) return false;
      if (stationId && !v.items.some((i) => i.stationId === stationId || i.stationId === null)) return false;
      if (stationId && s === "READY") {
        return hasAutoReadyAtStation(v, stationId);
      }
      return true;
    })
    .sort((a, b) => Date.parse(a.ticket.createdAt) - Date.parse(b.ticket.createdAt));
}

export function urgency(
  view: TicketView,
  now = Date.now(),
  thresholds?: UrgencyThresholds | null,
): "normal" | "warning" | "critical" {
  const warn = thresholds?.warningMinutes ?? DEFAULT_URGENCY.warningMinutes;
  const crit = thresholds?.criticalMinutes ?? DEFAULT_URGENCY.criticalMinutes;
  const minutes = (now - Date.parse(view.ticket.createdAt)) / 60000;
  return minutes >= crit ? "critical" : minutes >= warn ? "warning" : "normal";
}

export interface CourseGroup {
  course: string | null;
  items: Item[];
}

const COURSE_ORDER: Record<string, number> = {
  APPETIZER: 1,
  MAIN: 2,
  DESSERT: 3,
  BEVERAGE: 4,
};

function courseRank(course: string | null): number {
  if (!course) return 6;
  return COURSE_ORDER[course] ?? 5;
}

/**
 * Group non-cancelled items by course in the same order as KitchenTicketText:
 * APPETIZER -> MAIN -> DESSERT -> BEVERAGE -> other named courses -> ungrouped (ALL/blank).
 */
export function groupByCourse(items: Item[]): CourseGroup[] {
  const buckets = new Map<string, CourseGroup>();
  for (const item of items) {
    if (item.itemStatus === "CANCELLED") continue;
    const raw = (item.course ?? "").trim().toUpperCase();
    const normalized = !raw || raw === "ALL" ? null : raw;
    const key = normalized ?? "__ALL__";
    let group = buckets.get(key);
    if (!group) {
      group = { course: normalized, items: [] };
      buckets.set(key, group);
    }
    group.items.push(item);
  }
  return Array.from(buckets.values()).sort((a, b) => {
    const diff = courseRank(a.course) - courseRank(b.course);
    if (diff !== 0) return diff;
    return (a.course ?? "").localeCompare(b.course ?? "");
  });
}

export function statusToLane(status: Status): Lane | null {
  if (status === "NEW") return "NEW";
  if (status === "PREPARING") return "COOKING";
  if (status === "READY") return "READY";
  return null;
}

export function groupByLane(tickets: TicketView[], stationId: string | null): Record<Lane, TicketView[]> {
  const lanes: Record<Lane, TicketView[]> = { NEW: [], COOKING: [], READY: [] };
  for (const v of tickets) {
    const lane = statusToLane(stationStatus(v, stationId));
    if (lane) lanes[lane].push(v);
  }
  return lanes;
}

export function elapsed(view: TicketView, now = Date.now()): string {
  const secs = Math.max(0, Math.floor((now - Date.parse(view.ticket.createdAt)) / 1000));
  return `${Math.floor(secs / 60)}:${String(secs % 60).padStart(2, "0")}`;
}

/** Retry delay after failed syncs: base, 2x, 4x, capped at max (defaults: 3s, 6s, 12s, then every 20s). */
export function backoff(failures: number): number {
  const base = config.kdsBackoffBaseMs;
  return failures <= 0 ? base : Math.min(config.kdsBackoffMaxMs, base * 2 ** failures);
}

// ---------------------------------------------------------------- device storage

export interface Storage { getItem(k: string): string | null; setItem(k: string, v: string): void }

export function storageKey(merchantId: string, stationId: string | null) {
  return `elepay.kds.${merchantId}.${stationId ?? "all"}`;
}

export function load(store: Storage | null, key: string): KdsState {
  try {
    const raw = store?.getItem(key);
    if (!raw) return emptyState();
    const parsed = JSON.parse(raw) as KdsState;
    return { ...emptyState(), ...parsed };
  } catch {
    return emptyState();
  }
}

export function save(store: Storage | null, key: string, state: KdsState) {
  try {
    store?.setItem(key, JSON.stringify(state));
  } catch {
    /* storage full or blocked: the screen still works, it just will not survive a restart */
  }
}
