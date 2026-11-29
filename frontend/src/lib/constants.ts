import type { ExceptionStatus, ExceptionType, ShipmentState } from '../api/types.ts';

/**
 * Display labels and badge colours for the API's enumerations. Every badge also shows its label as text, so colour
 * is never the only signal. Class names are complete literals so Tailwind can find them.
 */

export const SHIPMENT_STATE_LABELS: Record<ShipmentState, string> = {
  PENDING: 'Pending',
  LABEL_CREATED: 'Label created',
  IN_TRANSIT: 'In transit',
  OUT_FOR_DELIVERY: 'Out for delivery',
  DELIVERY_FAILED: 'Delivery failed',
  EXCEPTION: 'Exception',
  RETURNING: 'Returning',
  DELIVERED: 'Delivered',
  RETURNED: 'Returned',
  CANCELLED: 'Cancelled',
};

export const SHIPMENT_STATE_STYLES: Record<ShipmentState, string> = {
  PENDING: 'bg-slate-100 text-slate-700 ring-slate-500/20',
  LABEL_CREATED: 'bg-indigo-50 text-indigo-700 ring-indigo-600/20',
  IN_TRANSIT: 'bg-blue-50 text-blue-700 ring-blue-600/20',
  OUT_FOR_DELIVERY: 'bg-teal-50 text-teal-700 ring-teal-600/20',
  DELIVERY_FAILED: 'bg-amber-50 text-amber-800 ring-amber-600/20',
  EXCEPTION: 'bg-red-50 text-red-700 ring-red-600/20',
  RETURNING: 'bg-violet-50 text-violet-700 ring-violet-600/20',
  DELIVERED: 'bg-green-50 text-green-700 ring-green-600/20',
  RETURNED: 'bg-zinc-100 text-zinc-700 ring-zinc-500/20',
  CANCELLED: 'bg-gray-100 text-gray-500 ring-gray-400/20',
};

export const EXCEPTION_TYPE_LABELS: Record<ExceptionType, string> = {
  STALLED: 'Stalled',
  LATE: 'Late',
  ANOMALY: 'Anomaly',
};

export const EXCEPTION_TYPE_STYLES: Record<ExceptionType, string> = {
  STALLED: 'bg-amber-50 text-amber-800 ring-amber-600/20',
  LATE: 'bg-orange-50 text-orange-700 ring-orange-600/20',
  ANOMALY: 'bg-fuchsia-50 text-fuchsia-700 ring-fuchsia-600/20',
};

export const EXCEPTION_STATUS_LABELS: Record<ExceptionStatus, string> = {
  OPEN: 'Open',
  ACKNOWLEDGED: 'Acknowledged',
  RESOLVED: 'Resolved',
};

export const EXCEPTION_STATUS_STYLES: Record<ExceptionStatus, string> = {
  OPEN: 'bg-red-50 text-red-700 ring-red-600/20',
  ACKNOWLEDGED: 'bg-amber-50 text-amber-800 ring-amber-600/20',
  RESOLVED: 'bg-green-50 text-green-700 ring-green-600/20',
};
