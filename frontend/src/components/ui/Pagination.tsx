import { ChevronLeft, ChevronRight } from 'lucide-react';
import { useId } from 'react';
import { formatNumber } from '../../lib/format.ts';
import { Button } from './Button.tsx';

interface PaginationProps {
  /** 1-based. */
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
  sizes: readonly number[];
  onPageChange: (page: number) => void;
  onSizeChange: (size: number) => void;
  disabled?: boolean;
}

export function Pagination({ page, size, totalElements, totalPages, sizes, onPageChange, onSizeChange, disabled }: PaginationProps) {
  const sizeId = useId();
  const first = totalElements === 0 ? 0 : (page - 1) * size + 1;
  const last = Math.min(page * size, totalElements);
  const lastPage = Math.max(totalPages, 1);

  return (
    <nav aria-label="Pagination" className="flex flex-col gap-3 text-sm text-slate-600 sm:flex-row sm:items-center sm:justify-between">
      <p aria-live="polite">
        {first > last
          ? `${formatNumber(totalElements)} in total`
          : <>Showing <span className="font-medium text-slate-900">{formatNumber(first)}–{formatNumber(last)}</span> of{' '}
            <span className="font-medium text-slate-900">{formatNumber(totalElements)}</span></>}
      </p>
      <div className="flex flex-wrap items-center gap-3">
        <label htmlFor={sizeId} className="flex items-center gap-2">
          Rows per page
          <select
            id={sizeId}
            value={size}
            onChange={(event) => onSizeChange(Number(event.target.value))}
            disabled={disabled}
            className="rounded-md border border-slate-300 bg-white px-2 py-1 text-sm text-slate-900 focus:border-blue-500 focus:ring-2 focus:ring-blue-500/20 focus:outline-none"
          >
            {sizes.map((option) => <option key={option} value={option}>{option}</option>)}
          </select>
        </label>
        <span>Page {formatNumber(page)} of {formatNumber(lastPage)}</span>
        <div className="flex gap-1">
          <Button variant="secondary" onClick={() => onPageChange(page - 1)} disabled={disabled || page <= 1} aria-label="Previous page">
            <ChevronLeft aria-hidden="true" className="size-4" />
          </Button>
          <Button variant="secondary" onClick={() => onPageChange(page + 1)} disabled={disabled || page >= lastPage} aria-label="Next page">
            <ChevronRight aria-hidden="true" className="size-4" />
          </Button>
        </div>
      </div>
    </nav>
  );
}
