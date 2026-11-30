import { useQuery } from '@tanstack/react-query';
import { clsx } from 'clsx';
import { Activity, AlertTriangle, BarChart3, KeyRound, LayoutDashboard, Package, Settings } from 'lucide-react';
import { Link, NavLink } from 'react-router';
import { queryKeys } from '../../api/queryKeys.ts';
import { getTenant } from '../../api/tenant.ts';
import { useApiConnection } from '../../auth/connection.ts';

const MAIN_NAVIGATION = [
  { to: '/overview', label: 'Overview', icon: LayoutDashboard },
  { to: '/shipments', label: 'Shipments', icon: Package },
  { to: '/exceptions', label: 'Exceptions', icon: AlertTriangle },
  { to: '/analytics', label: 'Analytics', icon: BarChart3 },
] as const;

function navLinkClass({ isActive }: { isActive: boolean }) {
  return clsx(
    'flex items-center gap-3 rounded-md px-3 py-2 text-sm motion-safe:transition-colors',
    'focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-blue-400',
    isActive ? 'bg-navy-800 font-medium text-white shadow-[inset_3px_0_0_var(--color-blue-500)]' : 'text-navy-300 hover:bg-navy-800/60 hover:text-white',
  );
}

export function Brand() {
  return (
    <Link to="/overview" className="flex items-center gap-2 rounded text-white focus-visible:outline-2 focus-visible:outline-blue-400">
      <Activity aria-hidden="true" className="size-5 text-blue-400" />
      <span className="text-lg font-semibold tracking-tight">LogiPulse</span>
    </Link>
  );
}

/** Sidebar contents, shared by the desktop sidebar and the mobile drawer. */
export function NavigationContent() {
  return (
    <div className="flex h-full flex-col">
      <div className="px-5 py-5">
        <Brand />
      </div>
      <nav aria-label="Primary" className="flex flex-1 flex-col gap-1 px-3">
        {MAIN_NAVIGATION.map(({ to, label, icon: Icon }) => (
          <NavLink key={to} to={to} className={navLinkClass}>
            <Icon aria-hidden="true" className="size-4" />
            {label}
          </NavLink>
        ))}
      </nav>
      <div className="flex flex-col gap-1 border-t border-navy-800 px-3 py-3">
        <NavLink to="/settings/api-keys" className={navLinkClass}>
          <KeyRound aria-hidden="true" className="size-4" />
          API keys
        </NavLink>
        <NavLink to="/settings/connection" className={navLinkClass}>
          <Settings aria-hidden="true" className="size-4" />
          API configuration
        </NavLink>
        <ConnectionStatus />
      </div>
    </div>
  );
}

/** Which tenant (and key prefix) the dashboard is connected as. */
function ConnectionStatus() {
  const { client, isConnected, keyPrefix } = useApiConnection();
  const tenant = useQuery({
    queryKey: queryKeys.tenant,
    queryFn: ({ signal }) => getTenant(client, { signal }),
    enabled: isConnected,
    staleTime: 5 * 60_000,
  });

  return (
    <div className="mt-3 flex items-start gap-2 px-3 text-xs text-navy-300">
      <span aria-hidden="true" className={clsx('mt-1 size-2 shrink-0 rounded-full', isConnected ? 'bg-green-400' : 'bg-slate-500')} />
      {isConnected ? (
        <span className="min-w-0">
          <span className="block truncate text-white">{tenant.data?.name ?? 'Connected'}</span>
          <span className="font-mono">{keyPrefix}</span>
        </span>
      ) : (
        <span>Not connected</span>
      )}
    </div>
  );
}
