import type { View, ViewComponent } from '@client/types.gen.ts';

import { ViewConfigModal } from '@app/components/ViewConfigModal';
import {
  Button,
  DataTable,
  Dropdown,
  ErrorBoundary,
  InlineLoading,
  Pagination,
  SkeletonText,
  Stack,
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from '@carbon/react';
import { getViewDataOptions, getViewsOptions } from '@client/@tanstack/react-query.gen.ts';
import { useFolderPermission } from '@app/context/usePermission.tsx';
import { keepPreviousData, useQuery } from '@tanstack/react-query';
import { Suspense, useMemo, useState } from 'react';

// Name of the system-managed default view. Mirrors ReservedNamespace.DEFAULT_VIEW_NAME on the backend.
// Keep in sync (no constant is emitted into the generated OpenAPI client, so this cannot be imported).
const DEFAULT_VIEW_NAME = 'h5m.default';

function formatCellValue(value: unknown): string {
  if (value == null) return '';
  if (typeof value === 'object') return JSON.stringify(value);
  return String(value);
}

const ViewDataTable = ({
  folderId,
  view,
}: {
  folderId: number;
  view: View;
}) => {
  const viewId = view.id;
  // Carbon Pagination is 1-based, the API is 0-based
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(10);
  const { data, isLoading, isError } = useQuery({
    ...getViewDataOptions({
      path: { folderId, viewId: viewId! },
      query: { page: page - 1, size: pageSize },
    }),
    placeholderData: keepPreviousData,
  });

  if (isLoading) return <SkeletonText paragraph={true} lineCount={5} />;
  if (isError) return <InlineLoading status="error" description="Failed to load view data" />;
  const rows = data?.items;
  const total = data?.total ?? 0;
  if (!rows || (rows.length === 0 && total === 0)) return <p>No data available</p>;

  const columns = (view.components ?? [])
    .sort((a: ViewComponent, b: ViewComponent) => (a.headerOrder ?? 0) - (b.headerOrder ?? 0))
    .map((c: ViewComponent) => ({
      key: c.nodeName ?? c.headerName ?? '',
      header: c.headerName ?? c.nodeName ?? '',
    }));

  const tableRows = rows.map((row: Record<string, unknown>, idx: number) => ({
    id: String(idx),
    ...Object.fromEntries(columns.map((col) => [col.key, formatCellValue(row[col.key])])),
  }));

  return (
    <Stack gap={3}>
      <DataTable rows={tableRows} headers={columns}>
        {({ rows: dataRows, headers, getTableProps, getHeaderProps, getRowProps }) => (
          <Table {...getTableProps()}>
            <TableHead>
              <TableRow>
                {headers.map((header) => (
                  <TableHeader {...getHeaderProps({ header })}>
                    {header.header}
                  </TableHeader>
                ))}
              </TableRow>
            </TableHead>
            <TableBody>
              {dataRows.map((row) => (
                <TableRow {...getRowProps({ row })}>
                  {row.cells.map((cell) => (
                    <TableCell key={cell.id}>{cell.value}</TableCell>
                  ))}
                </TableRow>
              ))}
            </TableBody>
          </Table>
        )}
      </DataTable>
      <Pagination
        totalItems={total}
        pageSize={pageSize}
        pageSizes={[10, 25, 50, 100]}
        page={page}
        onChange={({ page: newPage, pageSize: newPageSize }) => {
          setPage(newPage);
          setPageSize(newPageSize);
        }}
        size="sm"
      />
    </Stack>
  );
};

export const DataTab = ({ folderId, groupId }: { folderId: number; groupId: number }) => {
  const canModify = useFolderPermission(folderId);
  const { data: views, isLoading: viewsLoading } = useQuery(
    getViewsOptions({ path: { folderId } }),
  );
  const [selectedViewId, setSelectedViewId] = useState<number | null>(null);
  const [configModalOpen, setConfigModalOpen] = useState(false);
  const [editingView, setEditingView] = useState<View | null>(null);
  const [modalKey, setModalKey] = useState(0);

  const selectedView = useMemo((): View | null => {
    if (!views || views.length === 0) return null;
    if (selectedViewId != null) {
      return views.find((v: View) => v.id === selectedViewId) ?? views[0] ?? null;
    }
    // Prefer the system default view if it has components, otherwise pick the first view with components.
    const defaultView = views.find((v: View) => v.name === DEFAULT_VIEW_NAME) ?? null;
    if (defaultView && defaultView.components && defaultView.components.length > 0) {
      return defaultView;
    }
    const viewWithComponents = views.find((v: View) => v.components && v.components.length > 0) ?? null;
    return viewWithComponents ?? defaultView ?? views[0] ?? null;
  }, [views, selectedViewId]);

  if (viewsLoading) return <SkeletonText paragraph={true} lineCount={3} />;

  if (!views || views.length === 0) {
    return <p>No views configured</p>;
  }

  const dropdownItems = views.map((v: View) => ({
    id: String(v.id),
    text: v.name,
  }));

  return (
    <Stack gap={1}>
      <Stack orientation="horizontal" gap={1}>
        <Dropdown
          id="view-selector"
          titleText="View"
          label="Select a view"
          items={dropdownItems}
          selectedItem={selectedView ? { id: String(selectedView.id), text: selectedView.name } : undefined}
          itemToString={(item: { id: string; text: string }) => item?.text ?? ''}
          onChange={({ selectedItem }: { selectedItem: { id: string; text: string } | null }) => {
            setSelectedViewId(selectedItem ? Number(selectedItem.id) : null);
          }}
        />
        <Button
          kind="ghost"
          size="md"
          disabled={!canModify}
          onClick={() => {
            const latestView = views?.find((v: View) => v.id === selectedView?.id) ?? selectedView;
            setEditingView(latestView);
            setModalKey((k) => k + 1);
            setConfigModalOpen(true);
          }}
        >
          Configure
        </Button>
        <Button
          kind="ghost"
          size="md"
          disabled={!canModify}
          onClick={() => {
            setEditingView(null);
            setModalKey((k) => k + 1);
            setConfigModalOpen(true);
          }}
        >
          New View
        </Button>
      </Stack>
      {selectedView && (!selectedView.components || selectedView.components.length === 0) && (
        <p style={{ opacity: 0.7 }}>
          This view has no columns configured. Click <strong>Configure</strong> to select which nodes to display.
        </p>
      )}
      {selectedView && selectedView.components && selectedView.components.length > 0 && (
        <ViewDataTable
          key={`${String(selectedView.id)}-${String(selectedView.components?.length ?? 0)}-${selectedView.components?.map(c => String(c.nodeId)).join(',') ?? ''}`}
          folderId={folderId}
          view={selectedView}
        />
      )}
      <ErrorBoundary fallback={<InlineLoading status="error" description="Failed to load modal" />}>
        <Suspense fallback={<SkeletonText paragraph={true} lineCount={3} />}>
          <ViewConfigModal
            key={modalKey}
            open={configModalOpen}
            onClose={() => {
              setConfigModalOpen(false);
            }}
            folderId={folderId}
            groupId={groupId}
            view={editingView}
          />
        </Suspense>
      </ErrorBoundary>
    </Stack>
  );
};
