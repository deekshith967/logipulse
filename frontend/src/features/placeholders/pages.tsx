import { PlannedPage } from './PlannedPage.tsx';

/** Placeholders for the pages built in F6-F8. Each replaces its placeholder in the router when it lands. */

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
