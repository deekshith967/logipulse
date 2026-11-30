import { useQuery } from '@tanstack/react-query';
import { KeyRound, Plus, RefreshCw, ShieldAlert } from 'lucide-react';
import { useId, useState } from 'react';
import { listApiKeys } from '../../../api/apiKeys.ts';
import { queryKeys } from '../../../api/queryKeys.ts';
import type { ApiKeySummary } from '../../../api/types.ts';
import { useApiConnection } from '../../../auth/connection.ts';
import { Badge } from '../../../components/ui/Badge.tsx';
import { Button } from '../../../components/ui/Button.tsx';
import { Card } from '../../../components/ui/Card.tsx';
import { DateTime } from '../../../components/ui/DateTime.tsx';
import { PageHeader } from '../../../components/ui/PageHeader.tsx';
import { EmptyState, ErrorState, LoadingState } from '../../../components/ui/States.tsx';
import { Tabs } from '../../../components/ui/Tabs.tsx';
import { formatNumber } from '../../../lib/format.ts';
import { useDocumentTitle } from '../../../lib/useDocumentTitle.ts';
import { findCurrentKey, LAST_ACTIVE_EXPLANATION, revokeBlock } from './apiKeyRules.ts';
import { CreateApiKeyDialog } from './CreateApiKeyDialog.tsx';
import { RevokeApiKeyDialog } from './RevokeApiKeyDialog.tsx';

type Filter = 'active' | 'revoked' | 'all';

/**
 * The tenant's API keys: status, the key this browser uses, creating a key (shown once) and revoking keys. The list
 * never contains a secret. Any active key can manage every key of the tenant (the backend has no roles).
 */
export function ApiKeysPage() {
  useDocumentTitle('API keys');
  const { client, keyPrefix } = useApiConnection();
  const keys = useQuery({ queryKey: queryKeys.apiKeys, queryFn: ({ signal }) => listApiKeys(client, signal) });
  const [filter, setFilter] = useState<Filter>('active');
  const [creating, setCreating] = useState(false);
  const [revoking, setRevoking] = useState<ApiKeySummary | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  const all = keys.data ?? [];
  const current = findCurrentKey(all, keyPrefix);
  const activeCount = all.filter((k) => k.active).length;
  const shown = all.filter((k) => (filter === 'all' ? true : filter === 'active' ? k.active : !k.active));

  return (
    <div className="flex flex-col gap-6">
      <PageHeader
        title="API keys"
        description="Keys for this tenant. Each key gives full access to the API, including managing keys."
        actions={(
          <div className="flex flex-wrap gap-2">
            <Button variant="secondary" onClick={() => void keys.refetch()} disabled={keys.isFetching}>
              <RefreshCw aria-hidden="true" className={keys.isFetching ? 'size-4 motion-safe:animate-spin' : 'size-4'} />
              Refresh
            </Button>
            <Button onClick={() => { setNotice(null); setCreating(true); }}>
              <Plus aria-hidden="true" className="size-4" />
              Create key
            </Button>
          </div>
        )}
      />

      {/* Always mounted, so screen readers announce each outcome politely. */}
      <div role="status" className="empty:hidden">
        {notice && <p className="rounded-lg border border-green-200 bg-green-50 px-4 py-3 text-sm text-green-900">{notice}</p>}
      </div>

      <Card aria-label="API keys">
        {keys.isPending ? <LoadingState lines={4} label="Loading API keys" /> : keys.isError ? (
          <ErrorState error={keys.error} onRetry={() => void keys.refetch()} />
        ) : (
          <Tabs
            label="Show keys"
            selected={filter}
            onSelect={setFilter}
            tabs={[
              { key: 'active', label: `Active (${formatNumber(activeCount)})` },
              { key: 'revoked', label: `Revoked (${formatNumber(all.length - activeCount)})` },
              { key: 'all', label: `All (${formatNumber(all.length)})` },
            ]}
          >
            {shown.length === 0
              ? <EmptyState icon={KeyRound} title={filter === 'revoked' ? 'No revoked keys' : 'No keys to show'} />
              : <KeyTable keys={shown} allKeys={all} current={current} onRevoke={(key) => { setNotice(null); setRevoking(key); }} />}
          </Tabs>
        )}
      </Card>

      <div className="grid grid-cols-1 gap-6 lg:grid-cols-2">
        <Card title="Rotating a key">
          <ol className="list-decimal space-y-1.5 pl-5 text-sm text-slate-700">
            <li>Create a new key and store it where the application reads its secrets.</li>
            <li>Switch the application to the new key (for this browser: “Use this key in this browser”).</li>
            <li>Revoke the old key once nothing uses it.</li>
          </ol>
        </Card>
        <Card title={<span className="flex items-center gap-2"><ShieldAlert aria-hidden="true" className="size-4 text-slate-500" />Good to know</span>}>
          <ul className="list-disc space-y-1.5 pl-5 text-sm text-slate-700">
            <li>Any active key can create and revoke every key of this tenant; there are no roles or scopes.</li>
            <li>A key's secret is shown once, when it is created. LogiPulse stores only a hash.</li>
            <li>Revoked keys stay listed. There are no expiry or last-used dates.</li>
            <li>The tenant's last active key cannot be revoked here, so the tenant can never be locked out.</li>
          </ul>
        </Card>
      </div>

      {creating && (
        <CreateApiKeyDialog
          onClose={() => setCreating(false)}
          onSwitched={(prefix) => {
            setCreating(false);
            setNotice(`This browser now uses the new key ${prefix}. Revoke the old key when nothing else uses it.`);
          }}
        />
      )}
      {revoking && (
        <RevokeApiKeyDialog
          apiKey={revoking}
          keys={all}
          isCurrent={revoking.id === current?.id}
          onClose={() => setRevoking(null)}
          onRevoked={(key) => {
            setRevoking(null);
            setNotice(`Revoked “${key.label}” (${key.keyPrefix}).`);
          }}
        />
      )}
    </div>
  );
}

function KeyTable({ keys, allKeys, current, onRevoke }: {
  keys: readonly ApiKeySummary[];
  allKeys: readonly ApiKeySummary[];
  current: ApiKeySummary | undefined;
  onRevoke: (key: ApiKeySummary) => void;
}) {
  const explanationId = useId();
  const anyLastActive = keys.some((k) => revokeBlock(allKeys, k) === 'last-active');
  return (
    <div className="pt-4">
      {/* relative: keeps the visually hidden header text inside the scroll box instead of widening the page */}
      <div className="relative overflow-x-auto">
        <table className="w-full text-sm">
          <caption className="sr-only">API keys</caption>
          <thead className="text-left text-xs font-medium text-slate-500">
            <tr>
              <th scope="col" className="py-2 pr-3">Label</th>
              <th scope="col" className="hidden py-2 pr-3 sm:table-cell">Key</th>
              <th scope="col" className="py-2 pr-3">Status</th>
              <th scope="col" className="hidden py-2 pr-3 sm:table-cell">Created</th>
              <th scope="col" className="hidden py-2 pr-3 md:table-cell">Revoked</th>
              <th scope="col" className="py-2 text-right"><span className="sr-only">Actions</span></th>
            </tr>
          </thead>
          <tbody className="divide-y divide-slate-100">
            {keys.map((key) => {
              const block = revokeBlock(allKeys, key);
              return (
                <tr key={key.id}>
                  <td className="py-2.5 pr-3">
                    <span className="font-medium break-words text-slate-900">{key.label}</span>
                    {key.id === current?.id && <Badge className="ml-2 bg-blue-50 text-blue-800 ring-blue-200">This browser</Badge>}
                    {/* On phones the key prefix sits under the label instead of in its own column. */}
                    <span className="mt-0.5 block font-mono text-xs text-slate-600 sm:hidden">{key.keyPrefix}…</span>
                  </td>
                  <td className="hidden py-2.5 pr-3 font-mono whitespace-nowrap text-slate-700 sm:table-cell">{key.keyPrefix}…</td>
                  <td className="py-2.5 pr-3">
                    {key.active
                      ? <Badge className="bg-green-50 text-green-800 ring-green-200">Active</Badge>
                      : <Badge className="bg-slate-100 text-slate-700 ring-slate-200">Revoked</Badge>}
                  </td>
                  <td className="hidden py-2.5 pr-3 text-slate-600 sm:table-cell"><DateTime value={key.createdAt} /></td>
                  <td className="hidden py-2.5 pr-3 text-slate-600 md:table-cell"><DateTime value={key.revokedAt} /></td>
                  <td className="py-2.5 text-right">
                    {key.active && (
                      <Button
                        variant="danger"
                        // Blocked keys stay focusable (aria-disabled, not disabled) so keyboard and screen-reader users
                        // reach the explanation; activating one does nothing.
                        className="px-2.5 py-1 text-xs aria-disabled:cursor-not-allowed aria-disabled:opacity-50"
                        onClick={() => block !== 'last-active' && onRevoke(key)}
                        aria-disabled={block === 'last-active' ? true : undefined}
                        aria-describedby={block === 'last-active' ? explanationId : undefined}
                        aria-label={`Revoke ${key.label} (${key.keyPrefix})`}
                      >
                        Revoke
                      </Button>
                    )}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
      {anyLastActive && <p id={explanationId} className="mt-3 text-xs text-slate-500">{LAST_ACTIVE_EXPLANATION}</p>}
    </div>
  );
}
