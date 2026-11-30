import { API_KEY_LABEL_MAX_LENGTH } from '../../../api/apiKeys.ts';
import type { ApiKeySummary } from '../../../api/types.ts';

/** The backend's label rule (1-100 non-blank characters after trimming), checked before sending; null when valid. */
export function labelError(raw: string): string | null {
  const label = raw.trim();
  if (label.length === 0) {
    return 'Enter a label, e.g. the application or person that will use the key.';
  }
  if (label.length > API_KEY_LABEL_MAX_LENGTH) {
    return `Use at most ${API_KEY_LABEL_MAX_LENGTH} characters.`;
  }
  return null;
}

/**
 * The key this browser is connected with, found by its non-secret prefix (the API has no "current key" endpoint; the
 * prefix carries 32 random bits, so two keys of one tenant sharing it is not a practical concern).
 */
export function findCurrentKey(keys: readonly ApiKeySummary[], keyPrefix: string | null): ApiKeySummary | undefined {
  return keyPrefix ? keys.find((key) => key.active && key.keyPrefix === keyPrefix) : undefined;
}

export type RevokeBlock = 'already-revoked' | 'last-active';

/**
 * Why a key must not be revoked from the UI, or null. Revoking the tenant's last active key would lock the tenant out
 * for good: the backend allows it, and its bootstrap command can only create a new tenant, never a key for this one.
 */
export function revokeBlock(keys: readonly ApiKeySummary[], key: ApiKeySummary): RevokeBlock | null {
  if (!key.active) {
    return 'already-revoked';
  }
  return keys.filter((k) => k.active).length <= 1 ? 'last-active' : null;
}

export const LAST_ACTIVE_EXPLANATION = 'This is the only active key. Revoking it would lock this tenant out permanently, so create another key first.';
