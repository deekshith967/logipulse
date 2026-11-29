/**
 * Shows stored JSON (event payloads, exception details) as plain, pretty-printed text. Values from the API are never
 * rendered as HTML, so a payload cannot inject markup or script into the page.
 */
export function JsonView({ value, label }: { value: unknown; label: string }) {
  let text: string;
  try {
    text = JSON.stringify(value, null, 2) ?? 'null';
  }
  catch {
    text = String(value);
  }
  return (
    <pre aria-label={label} className="max-h-80 overflow-auto rounded-md bg-slate-900 p-3 font-mono text-xs leading-relaxed text-slate-100">
      {text}
    </pre>
  );
}
