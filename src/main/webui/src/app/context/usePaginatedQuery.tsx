import { useSuspenseQuery, type QueryKey, type UseSuspenseQueryOptions } from '@tanstack/react-query';
import { useState } from 'react';

export function usePaginatedQuery<TQueryFnData, TRow, TError, TKey extends QueryKey>(
  options: UseSuspenseQueryOptions<TQueryFnData, TError, TRow[], TKey>,
  initialPageSize = 10,
) {
  
  const [requestedPage, setRequestedPage] = useState(1);
  const [pageSize, setPageSize] = useState(initialPageSize);

  //1. fetch all the data (options.select, if present, projects it down to TRow[])
  const { data: items } = useSuspenseQuery(options);

  const totalItems = items.length;
  const page = Math.min(requestedPage, Math.max(Math.ceil(totalItems / pageSize), 1));

  const startIndex = (page - 1) * pageSize;
  const currentItems = items.slice(startIndex, startIndex + pageSize);

  const onChange = ({ page: newPage, pageSize: newPageSize }: { page: number; pageSize: number }) => {
    setRequestedPage(newPage);
    setPageSize(newPageSize);
  };

  return { currentItems, totalItems, page, pageSize, onChange };
}
