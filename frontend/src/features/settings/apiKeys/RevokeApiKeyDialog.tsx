import { useMutation, useQueryClient } from '@tanstack/react-query';
import { revokeApiKey } from '../../../api/apiKeys.ts';
import { ApiError, describeError } from '../../../api/errors.ts';
import { queryKeys } from '../../../api/queryKeys.ts';
import type { ApiKeySummary } from '../../../api/types.ts';
import { useApiConnection } from '../../../auth/connection.ts';
import { Alert } from '../../../components/ui/Alert.tsx';
import { Button } from '../../../components/ui/Button.tsx';
import { Dialog } from '../../../components/ui/Dialog.tsx';
import { LAST_ACTIVE_EXPLANATION, revokeBlock } from './apiKeyRules.ts';

interface RevokeApiKeyDialogProps {
  apiKey: ApiKeySummary;
  /** Every key of the tenant, to re-check the last-active rule at the moment of confirming. */
  keys: readonly ApiKeySummary[];
  /** The key is the one this browser is connected with. */
  isCurrent: boolean;
  onClose: () => void;
  onRevoked: (key: ApiKeySummary) => void;
}

/**
 * Confirms and revokes one key. Revoking is immediate and cannot be undone. The tenant's last active key is never
 * revoked from here (that would lock the tenant out for good). Revoking this browser's own key disconnects the
 * browser on purpose, with a message on the connection page, instead of waiting for the next request to fail.
 */
export function RevokeApiKeyDialog({ apiKey, keys, isCurrent, onClose, onRevoked }: RevokeApiKeyDialogProps) {
  const { client, disconnect } = useApiConnection();
  const queryClient = useQueryClient();
  const block = revokeBlock(keys, apiKey);
  const revoke = useMutation({
    mutationFn: () => revokeApiKey(client, apiKey.id),
    onSuccess: () => {
      if (isCurrent) {
        disconnect('revoked-own-key');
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
            onClick={() => block === null && revoke.mutate()}
            disabled={block !== null || revoke.isPending}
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
          <Alert tone="error" title="Could not revoke the key">
            {revoke.error instanceof ApiError && revoke.error.isNotFound ? 'This key no longer exists. The list has been refreshed.' : describeError(revoke.error)}
          </Alert>
        )}
      </div>
    </Dialog>
  );
}
