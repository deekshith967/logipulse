import { Activity, AlertTriangle, BarChart3, LayoutDashboard, Package, Settings } from 'lucide-react';

/**
 * F1 scaffold: a static preview of the application shell (dark navy sidebar, light workspace) that proves the
 * toolchain (React, TypeScript, Tailwind, icons) works. Routing, the API client and real pages follow in F2-F8.
 */
const NAVIGATION = [
  { label: 'Overview', icon: LayoutDashboard },
  { label: 'Shipments', icon: Package },
  { label: 'Exceptions', icon: AlertTriangle },
  { label: 'Analytics', icon: BarChart3 },
] as const;

export default function App() {
  return (
    <div className="flex min-h-screen">
      <aside className="hidden w-60 shrink-0 flex-col bg-navy-900 text-navy-300 lg:flex" aria-label="Main navigation">
        <div className="flex items-center gap-2 px-5 py-5 text-white">
          <Activity aria-hidden="true" className="size-5 text-blue-400" />
          <span className="text-lg font-semibold tracking-tight">LogiPulse</span>
        </div>
        <nav className="flex flex-1 flex-col gap-1 px-3">
          {NAVIGATION.map(({ label, icon: Icon }) => (
            <span key={label} className="flex items-center gap-3 rounded-md px-3 py-2 text-sm">
              <Icon aria-hidden="true" className="size-4" />
              {label}
            </span>
          ))}
        </nav>
        <div className="border-t border-navy-800 px-3 py-3">
          <span className="flex items-center gap-3 rounded-md px-3 py-2 text-sm">
            <Settings aria-hidden="true" className="size-4" />
            API configuration
          </span>
        </div>
      </aside>

      <main className="flex flex-1 items-center justify-center p-6">
        <section className="w-full max-w-lg rounded-xl border border-slate-200 bg-white p-8 shadow-sm">
          <h1 className="text-2xl font-semibold tracking-tight">LogiPulse dashboard</h1>
          <p className="mt-2 text-sm text-slate-500">
            Frontend scaffold (F1). The API connection, navigation and pages are built in the next steps.
          </p>
        </section>
      </main>
    </div>
  );
}
