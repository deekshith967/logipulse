import { Activity, AlertTriangle, BarChart3, LayoutDashboard, Package, Settings } from 'lucide-react';
import { AppProviders } from './app/AppProviders.tsx';
import { useApiConnection } from './auth/connection.ts';
import { ConnectionPage } from './features/settings/ConnectionPage.tsx';

/**
 * F2: the application shell preview with the API configuration page as its content. Routing and the other pages
 * (overview, shipments, exceptions, analytics) are added in F3-F8; until then their navigation items are inactive.
 */
const NAVIGATION = [
  { label: 'Overview', icon: LayoutDashboard },
  { label: 'Shipments', icon: Package },
  { label: 'Exceptions', icon: AlertTriangle },
  { label: 'Analytics', icon: BarChart3 },
] as const;

export default function App() {
  return (
    <AppProviders>
      <Shell />
    </AppProviders>
  );
}

function Shell() {
  const { isConnected, keyPrefix } = useApiConnection();
  return (
    <div className="flex min-h-screen">
      <aside className="hidden w-60 shrink-0 flex-col bg-navy-900 text-navy-300 lg:flex" aria-label="Main navigation">
        <div className="flex items-center gap-2 px-5 py-5 text-white">
          <Activity aria-hidden="true" className="size-5 text-blue-400" />
          <span className="text-lg font-semibold tracking-tight">LogiPulse</span>
        </div>
        <nav className="flex flex-1 flex-col gap-1 px-3">
          {NAVIGATION.map(({ label, icon: Icon }) => (
            <span key={label} className="flex items-center gap-3 rounded-md px-3 py-2 text-sm opacity-60" aria-disabled="true">
              <Icon aria-hidden="true" className="size-4" />
              {label}
            </span>
          ))}
        </nav>
        <div className="border-t border-navy-800 px-3 py-3">
          <span className="flex items-center gap-3 rounded-md bg-navy-800 px-3 py-2 text-sm text-white" aria-current="page">
            <Settings aria-hidden="true" className="size-4" />
            API configuration
          </span>
          <p className="mt-3 flex items-center gap-2 px-3 text-xs">
            <span aria-hidden="true" className={`size-2 rounded-full ${isConnected ? 'bg-green-400' : 'bg-slate-500'}`} />
            {isConnected ? <span className="font-mono">{keyPrefix}</span> : 'Not connected'}
          </p>
        </div>
      </aside>

      <main className="flex-1 p-6 lg:p-8">
        <ConnectionPage />
      </main>
    </div>
  );
}
