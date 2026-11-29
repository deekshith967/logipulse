import { PlannedPage } from './PlannedPage.tsx';

/** Placeholder for the page built in F8. Each replaces its placeholder in the router when it lands. */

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
