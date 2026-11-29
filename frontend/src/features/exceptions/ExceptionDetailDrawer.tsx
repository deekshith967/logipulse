import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { CheckCircle2, Eye } from 'lucide-react';
import { useCallback, useId, useState, type FormEvent } from 'react';
import { Link, useNavigate, useOutletContext, useParams } from 'react-router';
import { ApiError, describeError } from '../../api/errors.ts';
import { acknowledgeException, getException, RESOLUTION_NOTE_MAX_LENGTH, resolveException } from '../../api/exceptions.ts';
import { queryKeys } from '../../api/queryKeys.ts';
import type { ExceptionActor, ExceptionRecord } from '../../api/types.ts';
import { useApiConnection } from '../../auth/connection.ts';
import { ExceptionStatusBadge, ExceptionTypeBadge } from '../../components/status/StatusBadges.tsx';
import { Alert } from '../../components/ui/Alert.tsx';
import { Button } from '../../components/ui/Button.tsx';
import { DateTime } from '../../components/ui/DateTime.tsx';
import { Drawer } from '../../components/ui/Drawer.tsx';
import { JsonView } from '../../components/ui/JsonView.tsx';
import { ErrorState, LoadingState } from '../../components/ui/States.tsx';
import { EXCEPTION_TYPE_LABELS } from '../../lib/constants.ts';
import { exceptionDetailRows, summarizeException } from './describeException.ts';
import type { ExceptionsOutletContext } from './ExceptionsPage.tsx';

/**
 * One exception record (/exceptions/:exceptionId, over the list): details, lifecycle and the two actions the API
 * offers. Acknowledge: OPEN -> ACKNOWLEDGED. Resolve: OPEN or ACKNOWLEDGED -> RESOLVED, with a note.
 */
export function ExceptionDetailDrawer() {
  const { exceptionId = '' } = useParams();
  const { closeTo } = useOutletContext<ExceptionsOutletContext>();
  const navigate = useNavigate();
  const { client } = useApiConnection();
  const close = useCallback(() => void navigate(closeTo), [navigate, closeTo]);

  const record = useQuery({
    queryKey: queryKeys.exceptions.detail(exceptionId),
    queryFn: ({ signal }) => getException(client, exceptionId, signal),
  });

  const title = record.data ? `${EXCEPTION_TYPE_LABELS[record.data.type]} exception` : 'Exception';
  return (
    <Drawer title={title} onClose={close}>
      {record.isPending && <LoadingState lines={6} label="Loading exception" />}
      {record.isError && <ErrorState error={record.error} onRetry={() => void record.refetch()} notFoundTitle="Exception not found" />}
      {record.isSuccess && <ExceptionDetail record={record.data} />}
    </Drawer>
  );
}

function ExceptionDetail({ record }: { record: ExceptionRecord }) {
  const { client } = useApiConnection();
  const queryClient = useQueryClient();
  const [resolving, setResolving] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);

  /** The updated record is shown at once; every exception list (and count) is refreshed in the background. */
  function applied(updated: ExceptionRecord, message: string) {
    queryClient.setQueryData(queryKeys.exceptions.detail(updated.id), updated);
    void queryClient.invalidateQueries({ queryKey: queryKeys.exceptions.all, refetchType: 'active' });
    setNotice(message);
  }

  /** Someone else changed the record (409): show their state. */
  function onConflict(error: unknown) {
    if (error instanceof ApiError && error.isConflict) {
      void queryClient.invalidateQueries({ queryKey: queryKeys.exceptions.detail(record.id) });
      void queryClient.invalidateQueries({ queryKey: queryKeys.exceptions.all, refetchType: 'active' });
    }
  }

  const acknowledge = useMutation({
    mutationFn: () => acknowledgeException(client, record.id),
    onSuccess: (updated) => applied(updated, 'Acknowledged.'),
    onError: onConflict,
  });

  const canAcknowledge = record.status === 'OPEN';
  const canResolve = record.status !== 'RESOLVED';

  return (
    <div className="flex flex-col gap-6">
      <div className="flex flex-wrap items-center gap-2">
        <ExceptionTypeBadge type={record.type} />
        <ExceptionStatusBadge status={record.status} />
        <Link to={`/shipments/${encodeURIComponent(record.shipmentRef)}`} className="font-mono text-sm font-medium text-blue-700 hover:underline">
          {record.shipmentRef}
        </Link>
      </div>
      <p className="text-sm text-slate-700">{summarizeException(record)}</p>

      {notice && <Alert tone="success">{notice}</Alert>}
      {acknowledge.isError && (
        <Alert tone={acknowledge.error instanceof ApiError && acknowledge.error.isConflict ? 'warning' : 'error'} title="Could not acknowledge">
          {describeError(acknowledge.error)}
        </Alert>
      )}

      {(canAcknowledge || canResolve) && !resolving && (
        <div className="flex flex-wrap gap-2">
          {canAcknowledge && (
            <Button variant="secondary" onClick={() => { setNotice(null); acknowledge.mutate(); }} disabled={acknowledge.isPending}>
              <Eye aria-hidden="true" className="size-4" />
              {acknowledge.isPending ? 'Acknowledging…' : 'Acknowledge'}
            </Button>
          )}
          {canResolve && (
            <Button onClick={() => { setNotice(null); setResolving(true); }}>
              <CheckCircle2 aria-hidden="true" className="size-4" />
              Resolve…
            </Button>
          )}
        </div>
      )}
      {resolving && (
        <ResolveForm
          recordId={record.id}
          onCancel={() => setResolving(false)}
          onResolved={(updated) => { setResolving(false); applied(updated, 'Resolved.'); }}
          onConflict={onConflict}
        />
      )}

      <section aria-label="Lifecycle">
        <h3 className="text-sm font-semibold text-slate-900">Lifecycle</h3>
        <dl className="mt-2 grid grid-cols-1 gap-x-6 gap-y-2 text-sm sm:grid-cols-[max-content_1fr]">
          <dt className="text-slate-500">Opened</dt>
          <dd className="text-slate-900"><DateTime value={record.openedAt} /></dd>
          <dt className="text-slate-500">Acknowledged</dt>
          <dd className="text-slate-900"><DateTime value={record.acknowledgedAt} /><Actor actor={record.acknowledgedBy} /></dd>
          <dt className="text-slate-500">Resolved</dt>
          <dd className="text-slate-900"><DateTime value={record.resolvedAt} /><Actor actor={record.resolvedBy} /></dd>
          {record.resolutionNote && (
            <>
              <dt className="text-slate-500">Resolution note</dt>
              <dd className="whitespace-pre-wrap text-slate-900">{record.resolutionNote}</dd>
            </>
          )}
          <dt className="text-slate-500">Condition cleared</dt>
          <dd className="text-slate-900">
            <DateTime value={record.conditionClearedAt} />
            {record.conditionClearedAt && record.status !== 'RESOLVED' && (
              <p className="mt-1 text-xs text-slate-500">The condition no longer holds; the record stays open until someone resolves it.</p>
            )}
          </dd>
        </dl>
      </section>

      <section aria-label="Detection details">
        <h3 className="text-sm font-semibold text-slate-900">Detection details</h3>
        <dl className="mt-2 grid grid-cols-1 gap-x-6 gap-y-2 text-sm sm:grid-cols-[max-content_1fr]">
          {exceptionDetailRows(record).map(([label, value]) => (
            <div key={label} className="contents">
              <dt className="text-slate-500">{label}</dt>
              <dd className="break-all text-slate-900">{value}</dd>
            </div>
          ))}
          <dt className="text-slate-500">Detection key</dt>
          <dd className="font-mono text-xs break-all text-slate-700">{record.detectionKey}</dd>
        </dl>
        <details className="mt-3">
          <summary className="cursor-pointer text-xs font-medium text-blue-700">Raw details (JSON)</summary>
          <div className="mt-2"><JsonView value={record.details} label="Raw exception details" /></div>
        </details>
      </section>
    </div>
  );
}

function Actor({ actor }: { actor: ExceptionActor | null }) {
  return actor ? <span className="ml-2 font-mono text-xs text-slate-500">by {actor.keyPrefix}</span> : null;
}

interface ResolveFormProps {
  recordId: string;
  onCancel: () => void;
  onResolved: (record: ExceptionRecord) => void;
  onConflict: (error: unknown) => void;
}

function ResolveForm({ recordId, onCancel, onResolved, onConflict }: ResolveFormProps) {
  const { client } = useApiConnection();
  const noteId = useId();
  const hintId = useId();
  const errorId = useId();
  const [note, setNote] = useState('');
  const [localError, setLocalError] = useState<string | null>(null);

  const resolve = useMutation({
    mutationFn: (resolutionNote: string) => resolveException(client, recordId, resolutionNote),
    onSuccess: onResolved,
    onError: onConflict,
  });

  function onSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const trimmed = note.trim();
    if (!trimmed) {
      setLocalError('Enter a resolution note.');
      return;
    }
    if (trimmed.length > RESOLUTION_NOTE_MAX_LENGTH) {
      setLocalError(`The note can be at most ${RESOLUTION_NOTE_MAX_LENGTH} characters.`);
      return;
    }
    setLocalError(null);
    resolve.mutate(trimmed);
  }

  const error = localError ?? (resolve.isError ? describeError(resolve.error) : null);
  return (
    <form onSubmit={onSubmit} aria-label="Resolve exception" className="flex flex-col gap-2 rounded-lg border border-slate-200 p-4" noValidate>
      <label htmlFor={noteId} className="text-sm font-medium text-slate-700">Resolution note</label>
      <textarea
        id={noteId}
        value={note}
        onChange={(event) => { setNote(event.target.value); setLocalError(null); resolve.reset(); }}
        maxLength={RESOLUTION_NOTE_MAX_LENGTH}
        rows={4}
        aria-invalid={error ? true : undefined}
        aria-describedby={error ? `${hintId} ${errorId}` : hintId}
        className="w-full rounded-md border border-slate-300 px-3 py-2 text-sm text-slate-900 focus:border-blue-500 focus:ring-2 focus:ring-blue-500/20 focus:outline-none aria-invalid:border-red-400"
      />
      <p id={hintId} className="text-xs text-slate-500">What was done about it. Required; {note.trim().length} / {RESOLUTION_NOTE_MAX_LENGTH} characters.</p>
      {error && <p id={errorId} role="alert" className="text-sm text-red-700">{error}</p>}
      <div className="flex gap-2">
        <Button type="submit" disabled={resolve.isPending}>
          <CheckCircle2 aria-hidden="true" className="size-4" />
          {resolve.isPending ? 'Resolving…' : 'Resolve exception'}
        </Button>
        <Button variant="ghost" onClick={onCancel} disabled={resolve.isPending}>Cancel</Button>
      </div>
    </form>
  );
}
