import { PlannedPage } from './PlannedPage.tsx';

/** Placeholders for the pages built in F7-F8. Each replaces its placeholder in the router when it lands. */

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
