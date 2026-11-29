import { useParams } from 'react-router';
import { PlannedPage } from './PlannedPage.tsx';

/** Placeholders for the pages built in F4-F8. Each replaces its placeholder in the router when it lands. */

export function OverviewPlaceholder() {
  return (
    <PlannedPage
      title="Overview"
      description="Shipment and exception status for this tenant at a glance."
      step="F7"
      endpoints={['GET /v1/shipments/summary', 'GET /v1/exceptions', 'GET /v1/shipments']}
    />
  );
}

export function ShipmentsPlaceholder() {
  return (
    <PlannedPage
      title="Shipments"
      description="Filter, sort and page through this tenant's shipments."
      step="F4"
      endpoints={['GET /v1/shipments']}
    />
  );
}

export function ShipmentDetailPlaceholder() {
  const { shipmentRef = '' } = useParams();
  return (
    <PlannedPage
      title={`Shipment ${shipmentRef}`}
      description="Current state, event timeline, time travel and exceptions of one shipment."
      step="F5"
      endpoints={['GET /v1/shipments/{ref}', 'GET /v1/shipments/{ref}/timeline', 'GET /v1/shipments/{ref}/state']}
    />
  );
}

export function ExceptionsPlaceholder() {
  return (
    <PlannedPage
      title="Exceptions"
      description="Review, acknowledge and resolve stalled, late and anomalous shipments."
      step="F6"
      endpoints={['GET /v1/exceptions', 'POST /v1/exceptions/{id}/acknowledge', 'POST /v1/exceptions/{id}/resolve']}
    />
  );
}

export function AnalyticsPlaceholder() {
  return (
    <PlannedPage
      title="Analytics"
      description="Shipment state distribution and exception breakdowns."
      step="F8"
      endpoints={['GET /v1/shipments/summary', 'GET /v1/exceptions', 'GET /v1/shipments']}
    />
  );
}
