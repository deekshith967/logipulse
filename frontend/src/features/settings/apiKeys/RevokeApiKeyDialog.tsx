import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from 'react-router';
import { listApiKeys, revokeApiKey } from '../../../api/apiKeys.ts';
import { ApiError, describeError } from '../../../api/errors.ts';
import { queryKeys } from '../../../api/queryKeys.ts';
import type { ApiKeySummary } from '../../../api/types.ts';
import { useApiConnection } from '../../../auth/connection.ts';
import { Alert } from '../../../components/ui/Alert.tsx';
import { Button } from '../../../components/ui/Button.tsx';
import { Dialog } from '../../../components/ui/Dialog.tsx';
import { findCurrentKey, LAST_ACTIVE_EXPLANATION, revokeBlock, type RevokeBlock } from './apiKeyRules.ts';

interface RevokeApiKeyDialogProps {
  apiKey: ApiKeySummary;
  /** The keys as the page last loaded them; used for what the dialog shows before confirming. */
  keys: readonly ApiKeySummary[];
  /** The page believes this is the key this browser uses (shown as a warning; re-checked on confirm). */
  isCurrent: boolean;
  onClose: () => void;
  onRevoked: (key: ApiKeySummary) => void;
}

/** The fresh list said this key must not be revoked (now), or no longer exists. */
class RevokeRefusedError extends Error {
  readonly reason: RevokeBlock | 'gone';
  constructor(reason: RevokeBlock | 'gone') {
    super(reason);
    this.reason = reason;
  }
}

const REFUSED_MESSAGES: Record<RevokeRefusedError['reason'], string> = {
  'last-active': `It is now the only active key (the list was out of date and has been refreshed). ${LAST_ACTIVE_EXPLANATION}`,
  'already-revoked': 'This key has already been revoked. The list has been refreshed.',
  gone: 'This key no longer exists. The list has been refreshed.',
};

/**
 * Confirms and revokes one key. Revoking is immediate and cannot be undone. On confirm, the key list is fetched again
 * and the rules are re-checked against it before anything is sent, so a list that went stale (another client revoked
 * a key) cannot lead to revoking the tenant's last active key. Revoking this browser's own key (also re-checked on the
 * fresh list) disconnects the browser on purpose, with a message on the connection page.
 */
export function RevokeApiKeyDialog({ apiKey, keys, isCurrent, onClose, onRevoked }: RevokeApiKeyDialogProps) {
  const { client, disconnect, keyPrefix } = useApiConnection();
  const queryClient = useQueryClient();
  const navigate = useNavigate();
  const block = revokeBlock(keys, apiKey);
  const revoke = useMutation({
    mutationFn: async () => {
      const fresh = await queryClient.fetchQuery({ queryKey: queryKeys.apiKeys, queryFn: ({ signal }) => listApiKeys(client, signal), staleTime: 0 });
      const target = fresh.find((k) => k.id === apiKey.id);
      if (!target) {
        throw new RevokeRefusedError('gone');
      }
      const refused = revokeBlock(fresh, target);
      if (refused) {
        throw new RevokeRefusedError(refused);
      }
      const ownKey = findCurrentKey(fresh, keyPrefix)?.id === target.id;
      await revokeApiKey(client, target.id);
      return { ownKey };
    },
    onSuccess: ({ ownKey }) => {
      if (ownKey) {
        disconnect('revoked-own-key');
        // On purpose: the connection page explains what happened and is where the next key is entered.
        void navigate('/settings/connection', { replace: true });
        return;
      }
      void queryClient.invalidateQueries({ queryKey: queryKeys.apiKeys });
      onRevoked(apiKey);
    },
    onError: (error) => {
      if (error instanceof ApiError && error.isNotFound) {
        void queryClient.invalidateQueries({ queryKey: queryKeys.apiKeys });
      }
    },
  });
  const refusedNow = revoke.error instanceof RevokeRefusedError;

  return (
    <Dialog
      title="Revoke API key?"
      description={<>“{apiKey.label}” · <span className="font-mono">{apiKey.keyPrefix}</span></>}
      onClose={onClose}
      dismissible={!revoke.isPending}
      footer={(
        <>
          <Button variant="secondary" onClick={onClose} disabled={revoke.isPending}>Cancel</Button>
          <Button
            variant="danger"
            onClick={() => block === null && !refusedNow && revoke.mutate()}
            disabled={block !== null || refusedNow || revoke.isPending}
            aria-busy={revoke.isPending}
          >
            {revoke.isPending ? 'Revoking…' : 'Revoke key'}
          </Button>
        </>
      )}
    >
      <div className="flex flex-col gap-3 text-sm text-slate-700">
        {block === 'last-active' ? (
          <Alert tone="warning" title="This key cannot be revoked">{LAST_ACTIVE_EXPLANATION}</Alert>
        ) : (
          <>
            <p>Every application using this key stops working immediately. Revoking cannot be undone; the key stays listed as revoked.</p>
            {isCurrent && (
              <Alert tone="warning" title="This browser is using this key">
                After revoking it, this browser is disconnected and you need another active key to connect again.
              </Alert>
            )}
          </>
        )}
        {revoke.isError && (
          <Alert tone="error" title={refusedNow ? 'The key was not revoked' : 'Could not revoke the key'}>
            {revoke.error instanceof RevokeRefusedError
              ? REFUSED_MESSAGES[revoke.error.reason]
              : revoke.error instanceof ApiError && revoke.error.isNotFound ? REFUSED_MESSAGES.gone : describeError(revoke.error)}
          </Alert>
        )}
      </div>
    </Dialog>
  );
}
