/**
 * TypeScript mirrors of the LogiPulse REST API (backend Java records). Field names and value sets match the
 * backend exactly; timestamps are ISO-8601 UTC strings as serialised by the API.
 */

/** ISO-8601 timestamp string, e.g. "2026-09-01T12:05:00Z". */
export type IsoInstant = string;

// ------------------------------------------------------------------ enums

export const SHIPMENT_STATES = [
  'PENDING',
  'LABEL_CREATED',
  'IN_TRANSIT',
  'OUT_FOR_DELIVERY',
  'DELIVERY_FAILED',
  'EXCEPTION',
  'RETURNING',
  'DELIVERED',
  'RETURNED',
  'CANCELLED',
] as const;
export type ShipmentState = (typeof SHIPMENT_STATES)[number];

export const TERMINAL_SHIPMENT_STATES: readonly ShipmentState[] = ['DELIVERED', 'RETURNED', 'CANCELLED'];

export const SHIPMENT_SORT_FIELDS = [
  'createdAt',
  'updatedAt',
  'stateSince',
  'lastOccurredAt',
  'expectedDeliveryAt',
  'shipmentRef',
] as const;
export type ShipmentSortField = (typeof SHIPMENT_SORT_FIELDS)[number];
export type SortDirection = 'asc' | 'desc';

export const EXCEPTION_TYPES = ['STALLED', 'LATE', 'ANOMALY'] as const;
export type ExceptionType = (typeof EXCEPTION_TYPES)[number];

export const EXCEPTION_STATUSES = ['OPEN', 'ACKNOWLEDGED', 'RESOLVED'] as const;
export type ExceptionStatus = (typeof EXCEPTION_STATUSES)[number];

/** Values accepted by the `status` filter of GET /v1/exceptions (ACTIVE = OPEN + ACKNOWLEDGED, the default). */
export const EXCEPTION_STATUS_FILTERS = ['ACTIVE', 'OPEN', 'ACKNOWLEDGED', 'RESOLVED', 'ALL'] as const;
export type ExceptionStatusFilter = (typeof EXCEPTION_STATUS_FILTERS)[number];

// ------------------------------------------------------------------ tenant and health

/** GET /v1/tenant */
export interface Tenant {
  id: string;
  name: string;
  createdAt: IsoInstant;
}

/** GET /actuator/health (no API key). */
export interface Health {
  status: string;
}

// ------------------------------------------------------------------ shipments

/** One shipment (GET /v1/shipments/{ref} and list items). */
export interface Shipment {
  shipmentId: string;
  shipmentRef: string;
  state: ShipmentState;
  stateSince: IsoInstant | null;
  expectedDeliveryAt: IsoInstant | null;
  firstOccurredAt: IsoInstant | null;
  lastOccurredAt: IsoInstant | null;
  eventCount: number;
  ignoredEventCount: number;
  createdAt: IsoInstant;
  updatedAt: IsoInstant;
}

/** Query of GET /v1/shipments. Time ranges are half-open: from <= value < to. */
export interface ShipmentListQuery {
  state?: ShipmentState;
  /** Exact match. */
  shipmentRef?: string;
  createdFrom?: IsoInstant;
  createdTo?: IsoInstant;
  updatedFrom?: IsoInstant;
  updatedTo?: IsoInstant;
  /** "<field>" or "<field>,asc|desc"; default "createdAt,desc". */
  sort?: `${ShipmentSortField}` | `${ShipmentSortField},${SortDirection}`;
  /** Zero-based. */
  page?: number;
  /** 1-100, default 20. */
  size?: number;
}

/** GET /v1/shipments */
export interface ShipmentPage {
  content: Shipment[];
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
  /** The effective sort, e.g. "createdAt,desc". */
  sort: string;
}

/** GET /v1/shipments/summary. `byState` always contains every state (0 if none). */
export interface ShipmentSummary {
  totalShipments: number;
  byState: Record<ShipmentState, number>;
  withExpectedDelivery: number;
  withIgnoredEvents: number;
}

/** One event of GET /v1/shipments/{ref}/timeline. `payload` is the stored canonical JSON object. */
export interface TimelineEvent {
  eventId: string;
  eventType: string;
  occurredAt: IsoInstant;
  location: string | null;
  payload: unknown;
  payloadSha256: string;
  receivedAt: IsoInstant;
}

/** GET /v1/shipments/{ref}/timeline (events in the state machine's processing order). */
export interface ShipmentTimeline {
  shipmentId: string;
  shipmentRef: string;
  eventCount: number;
  events: TimelineEvent[];
}

/** GET /v1/shipments/{ref}/state?asOf= */
export interface HistoricalState {
  shipmentId: string;
  shipmentRef: string;
  asOf: IsoInstant;
  state: ShipmentState;
  stateSince: IsoInstant | null;
  expectedDeliveryAt: IsoInstant | null;
  firstOccurredAt: IsoInstant | null;
  lastOccurredAt: IsoInstant | null;
  eventCount: number;
  ignoredEventCount: number;
  totalEventCount: number;
  eventsAfterAsOf: number;
}

// ------------------------------------------------------------------ exceptions

/** The API key that acknowledged or resolved a record, by id and non-secret prefix. */
export interface ExceptionActor {
  keyId: string;
  keyPrefix: string;
}

export interface StalledDetails {
  state: string;
  frontier: string;
  threshold: string;
  progressPointEventId: string;
  progressPointFingerprint: string;
}

export interface LateDetails {
  state: string;
  expectedDeliveryAt: string;
  grace: string;
}

export interface AnomalyDetails {
  kind: string;
  stateBefore: string;
  eventId: string;
  eventType: string;
  occurredAt: string;
  eventFingerprint: string;
}

interface ExceptionRecordBase {
  id: string;
  shipmentId: string;
  shipmentRef: string;
  detectionKey: string;
  status: ExceptionStatus;
  openedAt: IsoInstant;
  acknowledgedAt: IsoInstant | null;
  acknowledgedBy: ExceptionActor | null;
  resolvedAt: IsoInstant | null;
  resolvedBy: ExceptionActor | null;
  resolutionNote: string | null;
  conditionClearedAt: IsoInstant | null;
}

/**
 * One exception record. `details` is the detection input written once by the worker; its known fields depend on
 * the type, but it is stored JSON, so render unknown shapes defensively.
 */
export type ExceptionRecord =
  | (ExceptionRecordBase & { type: 'STALLED'; details: StalledDetails })
  | (ExceptionRecordBase & { type: 'LATE'; details: LateDetails })
  | (ExceptionRecordBase & { type: 'ANOMALY'; details: AnomalyDetails });

/** Query of GET /v1/exceptions. */
export interface ExceptionListQuery {
  status?: ExceptionStatusFilter;
  type?: ExceptionType;
  /** Exact match. */
  shipmentRef?: string;
  page?: number;
  /** 1-100, default 20. */
  size?: number;
}

/** GET /v1/exceptions (always ordered by openedAt, newest first). */
export interface ExceptionPage {
  content: ExceptionRecord[];
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
}

/** Body of POST /v1/exceptions/{id}/resolve: 1-1000 non-blank characters. */
export interface ResolveExceptionRequest {
  resolutionNote: string;
}

// ------------------------------------------------------------------ API keys

/** GET /v1/api-keys and /v1/api-keys/{id}. Never contains the key itself. */
export interface ApiKeySummary {
  id: string;
  keyPrefix: string;
  label: string;
  createdAt: IsoInstant;
  revokedAt: IsoInstant | null;
  active: boolean;
}

/** POST /v1/api-keys (201): the only response that ever contains a plaintext key. */
export interface CreatedApiKey {
  id: string;
  keyPrefix: string;
  label: string;
  createdAt: IsoInstant;
  apiKey: string;
}

// ------------------------------------------------------------------ errors

/** RFC 9457 problem details, as returned by every API error (application/problem+json). */
export interface ProblemDetail {
  type?: string;
  title?: string;
  status?: number;
  detail?: string;
  instance?: string;
}
