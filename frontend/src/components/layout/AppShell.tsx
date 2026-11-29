import { Menu, X } from 'lucide-react';
import { useEffect, useRef, useState } from 'react';
import { Outlet, useLocation } from 'react-router';
import { Brand, NavigationContent } from './Navigation.tsx';

/**
 * Layout of every page: a dark navy sidebar on large screens (>= 1024 px); below that, a top bar whose menu button
 * opens the same navigation as a modal drawer (Escape, the backdrop or navigating closes it).
 */
export function AppShell() {
  const [drawerOpen, setDrawerOpen] = useState(false);
  const { pathname } = useLocation();
  const [lastPathname, setLastPathname] = useState(pathname);
  if (pathname !== lastPathname) {
    // Navigating (e.g. choosing a link in the drawer) closes the drawer.
    setLastPathname(pathname);
    setDrawerOpen(false);
  }

  return (
    <div className="min-h-screen lg:flex">
      <a
        href="#main"
        className="sr-only focus:not-sr-only focus:fixed focus:top-2 focus:left-2 focus:z-50 focus:rounded focus:bg-white focus:px-3 focus:py-2 focus:text-sm focus:shadow"
      >
        Skip to content
      </a>

      <aside aria-label="Main navigation" className="hidden w-60 shrink-0 bg-navy-900 lg:sticky lg:top-0 lg:block lg:h-screen">
        <NavigationContent />
      </aside>

      <header className="sticky top-0 z-30 flex items-center justify-between bg-navy-900 px-4 py-3 lg:hidden">
        <Brand />
        <MenuButton open={drawerOpen} onToggle={() => setDrawerOpen((open) => !open)} />
      </header>
      {drawerOpen && <NavigationDrawer onClose={() => setDrawerOpen(false)} />}

      <main id="main" tabIndex={-1} className="min-w-0 flex-1 px-4 py-6 focus:outline-none sm:px-6 lg:px-8 lg:py-8">
        <Outlet />
      </main>
    </div>
  );
}

function MenuButton({ open, onToggle }: { open: boolean; onToggle: () => void }) {
  return (
    <button
      type="button"
      onClick={onToggle}
      aria-label={open ? 'Close navigation' : 'Open navigation'}
      aria-expanded={open}
      aria-controls="navigation-drawer"
      className="rounded-md p-2 text-navy-300 hover:bg-navy-800 hover:text-white focus-visible:outline-2 focus-visible:outline-blue-400"
    >
      {open ? <X aria-hidden="true" className="size-5" /> : <Menu aria-hidden="true" className="size-5" />}
    </button>
  );
}

function NavigationDrawer({ onClose }: { onClose: () => void }) {
  const panel = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const previouslyFocused = document.activeElement as HTMLElement | null;
    panel.current?.querySelector<HTMLElement>('a, button')?.focus();
    function onKeyDown(event: KeyboardEvent) {
      if (event.key === 'Escape') {
        onClose();
      }
    }
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('keydown', onKeyDown);
      previouslyFocused?.focus();
    };
  }, [onClose]);

  return (
    <div className="fixed inset-0 z-40 lg:hidden">
      <div aria-hidden="true" className="absolute inset-0 bg-slate-900/50" onClick={onClose} />
      <div
        id="navigation-drawer"
        ref={panel}
        role="dialog"
        aria-modal="true"
        aria-label="Navigation"
        className="absolute inset-y-0 left-0 w-64 max-w-[80%] bg-navy-900 shadow-xl"
      >
        <NavigationContent />
      </div>
    </div>
  );
}
