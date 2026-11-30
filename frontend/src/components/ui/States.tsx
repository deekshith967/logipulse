import { clsx } from 'clsx';
import { AlertTriangle, Inbox, RefreshCw, SearchX } from 'lucide-react';
import type { ReactNode } from 'react';
import { ApiError, describeError } from '../../api/errors.ts';
import { Button } from './Button.tsx';

/** A grey placeholder block shown while data loads. */
export function Skeleton({ className }: { className?: string }) {
  return <div aria-hidden="true" className={clsx('motion-safe:animate-pulse rounded bg-slate-200', className)} />;
}

/** Placeholder lines with an accessible "Loading" announcement. */
export function LoadingState({ lines = 3, label = 'Loading' }: { lines?: number; label?: string }) {
  return (
    <div role="status" aria-label={label} className="flex flex-col gap-3 py-2">
      {Array.from({ length: lines }, (_, i) => (
        <Skeleton key={i} className={clsx('h-4', i === lines - 1 ? 'w-2/3' : 'w-full')} />
      ))}
    </div>
  );
}

interface EmptyStateProps {
  title: string;
  description?: ReactNode;
  action?: ReactNode;
  icon?: typeof Inbox;
}

/** Nothing to show (yet): a clear sentence and, where it helps, the next action. */
export function EmptyState({ title, description, action, icon: Icon = Inbox }: EmptyStateProps) {
  return (
    <div className="flex flex-col items-center gap-2 px-4 py-10 text-center">
      <Icon aria-hidden="true" className="size-8 text-slate-400" />
      <p className="text-sm font-medium text-slate-900">{title}</p>
      {description && <p className="max-w-md text-sm text-slate-500">{description}</p>}
      {action && <div className="mt-2">{action}</div>}
    </div>
  );
}

interface ErrorStateProps {
  error: unknown;
  onRetry?: () => void;
  /** Visible text of the retry button (default "Try again"). */
  retryLabel?: string;
  /** Accessible name of the retry button when the visible text needs context (must contain the visible text). */
  retryAccessibleName?: string;
  /** Shown for a 404 instead of the generic title. */
  notFoundTitle?: string;
}

/**
 * A failed request: the backend's own message (safe to show), and a retry button where retrying can help. A 404 gets
 * a "not found" presentation without a retry. A 401 never lands here: the app disconnects instead.
 */
export function ErrorState({ error, onRetry, retryLabel = 'Try again', retryAccessibleName, notFoundTitle = 'Not found' }: ErrorStateProps) {
  const notFound = error instanceof ApiError && error.isNotFound;
  const Icon = notFound ? SearchX : AlertTriangle;
  return (
    <div role="alert" className="flex flex-col items-center gap-2 px-4 py-10 text-center">
      <Icon aria-hidden="true" className={clsx('size-8', notFound ? 'text-slate-400' : 'text-red-500')} />
      <p className="text-sm font-medium text-slate-900">{notFound ? notFoundTitle : 'Something went wrong'}</p>
      <p className="max-w-md text-sm text-slate-500">{describeError(error)}</p>
      {onRetry && !notFound && (
        <Button variant="secondary" className="mt-2" onClick={onRetry} aria-label={retryAccessibleName}>
          <RefreshCw aria-hidden="true" className="size-4" />
          {retryLabel}
        </Button>
      )}
    </div>
  );
}
