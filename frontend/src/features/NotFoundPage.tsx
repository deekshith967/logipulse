import { SearchX } from 'lucide-react';
import { Link } from 'react-router';
import { Card } from '../components/ui/Card.tsx';
import { PageHeader } from '../components/ui/PageHeader.tsx';
import { EmptyState } from '../components/ui/States.tsx';
import { useDocumentTitle } from '../lib/useDocumentTitle.ts';

export function NotFoundPage() {
  useDocumentTitle('Page not found');
  return (
    <div className="flex flex-col gap-6">
      <PageHeader title="Page not found" />
      <Card>
        <EmptyState
          icon={SearchX}
          title="There is no page at this address."
          action={<Link to="/overview" className="text-sm font-medium text-blue-700 hover:underline">Go to the overview</Link>}
        />
      </Card>
    </div>
  );
}
