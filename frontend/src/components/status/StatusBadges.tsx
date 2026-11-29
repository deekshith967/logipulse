import type { ExceptionStatus, ExceptionType, ShipmentState } from '../../api/types.ts';
import {
  EXCEPTION_STATUS_LABELS,
  EXCEPTION_STATUS_STYLES,
  EXCEPTION_TYPE_LABELS,
  EXCEPTION_TYPE_STYLES,
  SHIPMENT_STATE_LABELS,
  SHIPMENT_STATE_STYLES,
} from '../../lib/constants.ts';
import { Badge } from '../ui/Badge.tsx';

/** The API value (e.g. OUT_FOR_DELIVERY) is kept as the tooltip, so the exact state is always discoverable. */
export function ShipmentStateBadge({ state }: { state: ShipmentState }) {
  return <Badge className={SHIPMENT_STATE_STYLES[state]} title={state}>{SHIPMENT_STATE_LABELS[state] ?? state}</Badge>;
}

export function ExceptionTypeBadge({ type }: { type: ExceptionType }) {
  return <Badge className={EXCEPTION_TYPE_STYLES[type]} title={type}>{EXCEPTION_TYPE_LABELS[type] ?? type}</Badge>;
}

export function ExceptionStatusBadge({ status }: { status: ExceptionStatus }) {
  return <Badge className={EXCEPTION_STATUS_STYLES[status]} title={status}>{EXCEPTION_STATUS_LABELS[status] ?? status}</Badge>;
}
