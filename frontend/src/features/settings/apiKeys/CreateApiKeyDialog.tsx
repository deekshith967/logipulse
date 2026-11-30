import { useMutation, useQueryClient } from '@tanstack/react-query';
import { Check, Copy, Eye, EyeOff, KeyRound } from 'lucide-react';
import { useId, useState, type FormEvent } from 'react';
import { API_KEY_LABEL_MAX_LENGTH, createApiKey } from '../../../api/apiKeys.ts';
import { describeError } from '../../../api/errors.ts';
import { queryKeys } from '../../../api/queryKeys.ts';
import type { CreatedApiKey } from '../../../api/types.ts';
import { useApiConnection } from '../../../auth/connection.ts';
import { Alert } from '../../../components/ui/Alert.tsx';
import { Button } from '../../../components/ui/Button.tsx';
import { Dialog } from '../../../components/ui/Dialog.tsx';
import { labelError } from './apiKeyRules.ts';

interface CreateApiKeyDialogProps {
  onClose: () => void;
  /** Called after the browser switched to the new key. */
  onSwitched: (keyPrefix: string) => void;
}

/**
 * Issues a key, then shows its plaintext exactly once. The plaintext lives only in this dialog's state: the request's
 * result is dropped from TanStack Query's mutation cache at once (gcTime 0 and reset), it never enters the query
 * cache, a URL, storage or a log, and it is gone when the dialog closes. Closing requires confirming the key was
 * stored, because it can never be shown again (the backend keeps only a hash).
 */
export function CreateApiKeyDialog({ onClose, onSwitched }: CreateApiKeyDialogProps) {
  const { client, connect } = useApiConnection();
  const queryClient = useQueryClient();
  const [label, setLabel] = useState('');
  // Errors appear after the first attempt to create, then update as the label changes (not on blur, which also
  // fires when focus moves for reasons other than leaving the field).
  const [attempted, setAttempted] = useState(false);
  const [created, setCreated] = useState<CreatedApiKey | null>(null);
  const create = useMutation({
    mutationFn: (value: string) => createApiKey(client, value),
    gcTime: 0,
    onSuccess: (result) => {
      setCreated(result);
      create.reset(); // keep the plaintext out of the mutation cache
      void queryClient.invalidateQueries({ queryKey: queryKeys.apiKeys });
    },
  });
  const error = attempted ? labelError(label) : null;
  const labelId = useId();
  const hintId = useId();
  const errorId = useId();

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setAttempted(true);
    if (labelError(label) === null && !create.isPending) {
      create.mutate(label);
    }
  }

  if (created) {
    return (
      <OneTimeKey
        created={created}
        onDone={() => {
          setCreated(null);
          onClose();
        }}
        onUseHere={() => {
          const prefix = created.keyPrefix;
          connect(created.apiKey);
          setCreated(null);
          onSwitched(prefix);
        }}
      />
    );
  }

  return (
    <Dialog
      title="Create API key"
      description="The new key can use the whole API for this tenant, including managing keys."
      onClose={onClose}
      dismissible={!create.isPending}
      footer={(
        <>
          <Button variant="secondary" onClick={onClose} disabled={create.isPending}>Cancel</Button>
          <Button type="submit" form={labelId + '-form'} disabled={create.isPending} aria-busy={create.isPending}>
            {create.isPending ? 'Creating…' : 'Create key'}
          </Button>
        </>
      )}
    >
      <form id={labelId + '-form'} onSubmit={submit} noValidate className="flex flex-col gap-2">
        <label htmlFor={labelId} className="text-sm font-medium text-slate-700">Label</label>
        <input
          id={labelId}
          data-autofocus
          value={label}
          onChange={(event) => setLabel(event.target.value)}
          maxLength={API_KEY_LABEL_MAX_LENGTH}
          autoComplete="off"
          spellCheck={false}
          aria-invalid={error ? true : undefined}
          aria-describedby={error ? `${hintId} ${errorId}` : hintId}
          className="rounded-md border border-slate-300 px-3 py-2 text-sm focus-visible:outline-2 focus-visible:outline-blue-600"
        />
        <p id={hintId} className="flex justify-between gap-2 text-xs text-slate-500">
          <span>Who or what will use it, e.g. “Warehouse scanner” or “Reporting job”.</span>
          <span className="tabular-nums">{label.trim().length}/{API_KEY_LABEL_MAX_LENGTH}</span>
        </p>
        {error && <p id={errorId} className="text-sm text-red-700">{error}</p>}
        {create.isError && <Alert tone="error" title="Could not create the key">{describeError(create.error)}</Alert>}
      </form>
    </Dialog>
  );
}

function OneTimeKey({ created, onDone, onUseHere }: { created: CreatedApiKey; onDone: () => void; onUseHere: () => void }) {
  const [visible, setVisible] = useState(false);
  const [stored, setStored] = useState(false);
  const [copied, setCopied] = useState<'idle' | 'copied' | 'failed'>('idle');
  const fieldId = useId();
  const canCopy = typeof navigator !== 'undefined' && typeof navigator.clipboard?.writeText === 'function';

  async function copy() {
    try {
      await navigator.clipboard.writeText(created.apiKey);
      setCopied('copied');
    } catch {
      setCopied('failed');
    }
  }

  return (
    <Dialog
      title="Store your new API key"
      description={<>“{created.label}” · <span className="font-mono">{created.keyPrefix}</span></>}
      onClose={onDone}
      dismissible={stored}
      footer={(
        <>
          <Button variant="secondary" onClick={onUseHere} disabled={!stored}>Use this key in this browser</Button>
          <Button onClick={onDone} disabled={!stored}>Done</Button>
        </>
      )}
    >
      <div className="flex flex-col gap-4">
        <Alert tone="warning" title="This is the only time this key is shown">
          LogiPulse keeps only a hash of it. Store it now in a password manager or your application's secret store;
          if it is lost, create a new key and revoke this one.
        </Alert>
        <div className="flex flex-col gap-1.5">
          <label htmlFor={fieldId} className="flex items-center gap-1.5 text-sm font-medium text-slate-700">
            <KeyRound aria-hidden="true" className="size-4 text-slate-500" />
            API key
          </label>
          <div className="flex gap-2">
            <input
              id={fieldId}
              data-autofocus
              readOnly
              type={visible ? 'text' : 'password'}
              value={created.apiKey}
              onFocus={(event) => event.currentTarget.select()}
              autoComplete="off"
              spellCheck={false}
              className="min-w-0 flex-1 rounded-md border border-slate-300 bg-slate-50 px-3 py-2 font-mono text-sm"
            />
            <Button variant="secondary" onClick={() => setVisible((v) => !v)} aria-label={visible ? 'Hide API key' : 'Show API key'} aria-pressed={visible}>
              {visible ? <EyeOff aria-hidden="true" className="size-4" /> : <Eye aria-hidden="true" className="size-4" />}
            </Button>
            {canCopy && (
              <Button variant="secondary" onClick={() => void copy()} aria-label="Copy API key">
                {copied === 'copied' ? <Check aria-hidden="true" className="size-4" /> : <Copy aria-hidden="true" className="size-4" />}
              </Button>
            )}
          </div>
          <p role="status" className="min-h-4 text-xs text-slate-500">
            {copied === 'copied' && 'Copied. Clipboard managers may keep a copy; clear it once the key is stored.'}
            {copied === 'failed' && 'Could not copy. Select the key and copy it manually.'}
          </p>
        </div>
        <label className="flex items-start gap-2 text-sm text-slate-700">
          <input type="checkbox" checked={stored} onChange={(event) => setStored(event.target.checked)} className="mt-0.5 size-4" />
          I have stored this key securely.
        </label>
      </div>
    </Dialog>
  );
}
