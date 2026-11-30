import { X } from 'lucide-react';
import { useEffect, useId, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { createPortal } from 'react-dom';

interface DialogProps {
  title: ReactNode;
  /** A short line under the title; also the dialog's accessible description. */
  description?: ReactNode;
  onClose: () => void;
  /** When false, Escape, the backdrop and the close button do nothing (e.g. until a one-time secret is confirmed stored). */
  dismissible?: boolean;
  children: ReactNode;
  /** Buttons along the bottom. */
  footer?: ReactNode;
}

const FOCUSABLE = 'a[href], button:not([disabled]), input:not([disabled]), textarea:not([disabled]), select:not([disabled]), [tabindex]:not([tabindex="-1"])';

/**
 * A centred modal dialog (role="dialog", aria-modal), rendered in its own element at the end of <body>. While it is
 * open every other child of <body> (the app) is made `inert`, so neither the keyboard nor assistive technology can
 * reach the page behind it. Focus moves into it when it opens, Tab stays inside it, and focus returns to where it was
 * when it closes (after the page is no longer inert). Escape, the backdrop or the close button close it while it is
 * dismissible.
 */
export function Dialog({ title, description, onClose, dismissible = true, children, footer }: DialogProps) {
  const titleId = useId();
  const descriptionId = useId();
  const panel = useRef<HTMLDivElement>(null);
  const [host] = useState(() => document.createElement('div'));
  // Read the latest values inside the long-lived key handler without re-running the focus effect.
  const latest = useRef({ onClose, dismissible });
  useEffect(() => {
    latest.current = { onClose, dismissible };
  });

  useLayoutEffect(() => {
    const previouslyFocused = document.activeElement as HTMLElement | null;
    document.body.appendChild(host);
    // The attribute (not the property) so it also works where `inert` is not implemented as a property.
    const madeInert = [...document.body.children].filter((el) => el !== host && !el.hasAttribute('inert'));
    for (const el of madeInert) {
      el.setAttribute('inert', '');
    }
    const first = panel.current?.querySelector<HTMLElement>('[data-autofocus]') ?? panel.current?.querySelector<HTMLElement>(FOCUSABLE);
    (first ?? panel.current)?.focus();
    function onKeyDown(event: KeyboardEvent) {
      if (event.key === 'Escape' && latest.current.dismissible) {
        event.preventDefault();
        latest.current.onClose();
        return;
      }
      if (event.key === 'Tab' && panel.current) {
        const items = [...panel.current.querySelectorAll<HTMLElement>(FOCUSABLE)];
        if (items.length === 0) {
          event.preventDefault();
          return;
        }
        const firstItem = items[0]!;
        const lastItem = items.at(-1)!;
        if (event.shiftKey && (document.activeElement === firstItem || !panel.current.contains(document.activeElement))) {
          event.preventDefault();
          lastItem.focus();
        } else if (!event.shiftKey && (document.activeElement === lastItem || !panel.current.contains(document.activeElement))) {
          event.preventDefault();
          firstItem.focus();
        }
      }
    }
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('keydown', onKeyDown);
      for (const el of madeInert) {
        el.removeAttribute('inert');
      }
      host.remove();
      if (previouslyFocused?.isConnected) {
        previouslyFocused.focus();
      }
    };
  }, [host]);

  return createPortal(
    <div className="fixed inset-0 z-50 flex items-end justify-center p-4 sm:items-center">
      <div aria-hidden="true" className="absolute inset-0 bg-slate-900/40" onClick={() => dismissible && onClose()} />
      <div
        ref={panel}
        role="dialog"
        aria-modal="true"
        aria-labelledby={titleId}
        aria-describedby={description ? descriptionId : undefined}
        tabIndex={-1}
        className="relative flex max-h-[calc(100dvh-2rem)] w-full max-w-lg flex-col rounded-xl bg-white shadow-xl focus:outline-none"
      >
        <header className="flex items-start justify-between gap-4 border-b border-slate-200 px-5 py-4">
          <div>
            <h2 id={titleId} className="text-lg font-semibold text-slate-900">{title}</h2>
            {description && <p id={descriptionId} className="mt-0.5 text-sm text-slate-500">{description}</p>}
          </div>
          {dismissible && (
            <button
              type="button"
              onClick={onClose}
              aria-label="Close"
              className="rounded-md p-1.5 text-slate-500 hover:bg-slate-100 hover:text-slate-700 focus-visible:outline-2 focus-visible:outline-blue-600"
            >
              <X aria-hidden="true" className="size-5" />
            </button>
          )}
        </header>
        <div className="overflow-y-auto px-5 py-4">{children}</div>
        {footer && <footer className="flex flex-wrap justify-end gap-2 border-t border-slate-200 px-5 py-3">{footer}</footer>}
      </div>
    </div>,
    host,
  );
}
