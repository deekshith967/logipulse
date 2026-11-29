import { Construction } from 'lucide-react';
import type { ReactNode } from 'react';
import { Card } from '../../components/ui/Card.tsx';
import { PageHeader } from '../../components/ui/PageHeader.tsx';
import { EmptyState } from '../../components/ui/States.tsx';
import { useDocumentTitle } from '../../lib/useDocumentTitle.ts';

interface PlannedPageProps {
  title: string;
  description: string;
  /** Roadmap step that builds this page, e.g. "F4". */
  step: string;
  /** The real backend endpoints the page will use. */
  endpoints: string[];
  children?: ReactNode;
}

/** Placeholder for a page that a later roadmap step builds; it already names the endpoints that will power it. */
export function PlannedPage({ title, description, step, endpoints, children }: PlannedPageProps) {
  useDocumentTitle(title);
  return (
    <div className="flex flex-col gap-6">
      <PageHeader title={title} description={description} />
      {children}
      <Card>
        <EmptyState
          icon={Construction}
          title={`Built in step ${step}`}
          description={(
            <>
              Powered by{' '}
              {endpoints.map((endpoint, i) => (
                <span key={endpoint}>
                  {i > 0 && ', '}
                  <code className="font-mono text-xs">{endpoint}</code>
                </span>
              ))}
              .
            </>
          )}
        />
      </Card>
    </div>
  );
}
