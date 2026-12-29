import React, { useCallback, useEffect, useState } from 'react';
import { ChevronDown, ChevronLeft, ChevronRight, FileText, RefreshCw, Search } from 'lucide-react';
import { api, formatDateTime } from '../api/client';
import { AuditLogItem, PageResponse } from '../types/index';

export const AuditLogsPage: React.FC = () => {
  const [data, setData] = useState<PageResponse<AuditLogItem>>({ items: [], total: 0, page: 1, size: 20 });
  const [entityType, setEntityType] = useState('');
  const [q, setQ] = useState('');
  const [page, setPage] = useState(1);
  const [expandedId, setExpandedId] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(
    async (signal?: AbortSignal) => {
      setLoading(true);
      const qs = new URLSearchParams({ page: String(page), size: '20' });
      if (entityType) qs.set('entityType', entityType);
      if (q.trim()) qs.set('q', q.trim());
      try {
        const res = await api.get<PageResponse<AuditLogItem>>(`/api/v1/audit-logs?${qs.toString()}`, { signal });
        if (signal?.aborted) return;
        setData(res);
        setError(null);
      } catch (err) {
        if (signal?.aborted || (err instanceof DOMException && err.name === 'AbortError')) return;
        setError(err instanceof Error ? err.message : '采集失败');
      } finally {
        if (!signal?.aborted) setLoading(false);
      }
    },
    [page, entityType, q],
  );

  useEffect(() => {
    const ctrl = new AbortController();
    load(ctrl.signal);
    return () => ctrl.abort();
  }, [load]);

  const totalPages = Math.max(1, Math.ceil(data.total / data.size));

  return (
    <div className="tb-card overflow-hidden animate-fade-in">
      <div className="p-4 border-b border-slate-200 flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-2">
          <FileText className="w-5 h-5 text-[#305680]" />
          <h2 className="text-[16px] font-medium text-slate-800">操作审计日志（只读）</h2>
          <span className="text-[12px] text-slate-600 bg-slate-100 px-2 py-0.5 rounded font-mono">共 {data.total} 条</span>
        </div>
        <div className="flex items-center gap-2 flex-wrap">
          <div className="relative">
            <Search className="w-4 h-4 text-slate-400 absolute left-2.5 top-1/2 -translate-y-1/2" />
            <input
              value={q}
              onChange={(e) => {
                setQ(e.target.value);
                setPage(1);
              }}
              placeholder="搜索操作人 / 对象 / 动作..."
              className="pl-8 pr-3 py-1.5 border border-slate-300 rounded text-[13px] w-48 focus:outline-none focus:border-[#305680]"
            />
          </div>
          <select
            value={entityType}
            onChange={(e) => {
              setEntityType(e.target.value);
              setPage(1);
            }}
            className="px-2.5 py-1.5 border border-slate-300 rounded text-[13px] bg-white"
          >
            <option value="">全部实体</option>
            <option value="DEVICE">设备 (DEVICE)</option>
            <option value="RACK">机柜 (RACK)</option>
            <option value="ALARM_RULE">规则 (ALARM_RULE)</option>
            <option value="ALARM">告警 (ALARM)</option>
            <option value="USER">用户 (USER)</option>
          </select>
          <button
            onClick={() => load()}
            className="p-1.5 rounded border border-slate-300 hover:bg-slate-50 text-slate-600"
            aria-label="刷新审计日志"
          >
            <RefreshCw className={`w-4 h-4 ${loading ? 'animate-spin' : ''}`} />
          </button>
        </div>
      </div>

      {error && (
        <div role="alert" className="mx-4 mt-3 p-3 rounded bg-red-50 border border-red-200 text-red-700 text-[12px] flex items-center justify-between">
          <span>采集失败：{error}</span>
          <button onClick={() => load()} className="px-2.5 py-0.5 rounded bg-white border border-red-300">重试</button>
        </div>
      )}

      <div className="overflow-x-auto">
        <table className="w-full text-[12.5px] min-w-[820px]">
          <thead className="bg-slate-50 border-b border-slate-200 text-slate-600 text-left whitespace-nowrap">
            <tr>
              <th className="px-4 py-3 font-medium">时间</th>
              <th className="px-4 py-3 font-medium">操作人</th>
              <th className="px-4 py-3 font-medium">操作类型</th>
              <th className="px-4 py-3 font-medium">实体</th>
              <th className="px-4 py-3 font-medium">结果</th>
              <th className="px-4 py-3 font-medium">来源 IP</th>
              <th className="px-4 py-3 font-medium text-right">变更快照</th>
            </tr>
          </thead>
          <tbody className="divide-y divide-slate-100">
            {data.items.length === 0 ? (
              <tr>
                <td colSpan={7} className="px-4 py-10 text-center text-slate-500">
                  {error ? '审计日志采集失败，请点击重试' : loading ? '正在加载审计日志...' : '暂无审计日志记录'}
                </td>
              </tr>
            ) : (
              data.items.map((row) => (
                <React.Fragment key={row.id}>
                  <tr className="hover:bg-slate-50">
                    <td className="px-4 py-2.5 font-mono text-[11px] text-slate-500 whitespace-nowrap">{formatDateTime(row.createdAt)}</td>
                    <td className="px-4 py-2.5 font-medium text-slate-800 whitespace-nowrap">{row.actorName}</td>
                    <td className="px-4 py-2.5 font-mono text-[11px] text-[#305680] whitespace-nowrap">{row.action}</td>
                    <td className="px-4 py-2.5 whitespace-nowrap">
                      <span className="text-[10px] px-1.5 py-0.5 rounded bg-slate-100 text-slate-600 mr-1.5">{row.entityType}</span>
                      {row.entityName ?? row.entityId ?? '-'}
                    </td>
                    <td className="px-4 py-2.5 whitespace-nowrap">
                      <span className={`px-1.5 py-0.5 rounded text-[11px] ${row.result === 'SUCCESS' ? 'bg-emerald-50 text-emerald-700' : 'bg-red-50 text-red-700'}`}>
                        {row.result}
                      </span>
                    </td>
                    <td className="px-4 py-2.5 font-mono text-[11px] text-slate-500">{row.clientIp ?? '-'}</td>
                    <td className="px-4 py-2.5 text-right whitespace-nowrap">
                      <button
                        onClick={() => setExpandedId(expandedId === row.id ? null : row.id)}
                        className="inline-flex items-center gap-1 text-[11px] text-[#305680] hover:underline"
                      >
                        差异 <ChevronDown className={`w-3.5 h-3.5 transition-transform ${expandedId === row.id ? 'rotate-180' : ''}`} />
                      </button>
                    </td>
                  </tr>
                  {expandedId === row.id && (
                    <tr className="bg-slate-50">
                      <td colSpan={7} className="px-4 py-3">
                        <div className="grid grid-cols-1 md:grid-cols-2 gap-3 font-mono text-[11px]">
                          <div>
                            <div className="text-slate-500 mb-1">修改前 (Before)</div>
                            <pre className="bg-white border border-slate-200 rounded p-2 overflow-x-auto max-h-40">
                              {row.before ? JSON.stringify(row.before, null, 2) : 'null'}
                            </pre>
                          </div>
                          <div>
                            <div className="text-slate-500 mb-1">修改后 (After)</div>
                            <pre className="bg-white border border-slate-200 rounded p-2 overflow-x-auto max-h-40">
                              {row.after ? JSON.stringify(row.after, null, 2) : 'null'}
                            </pre>
                          </div>
                        </div>
                      </td>
                    </tr>
                  )}
                </React.Fragment>
              ))
            )}
          </tbody>
        </table>
      </div>

      <div className="px-4 py-3 border-t border-slate-200 flex items-center justify-between text-[12px] text-slate-600 bg-slate-50/50">
        <span>
          第 {page} / {totalPages} 页 · 共 {data.total} 条
        </span>
        <div className="flex items-center gap-1">
          <button disabled={page <= 1} onClick={() => setPage((p) => p - 1)} aria-label="上一页" className="p-1.5 rounded hover:bg-slate-200 disabled:opacity-35">
            <ChevronLeft className="w-4 h-4" />
          </button>
          <button disabled={page >= totalPages} onClick={() => setPage((p) => p + 1)} aria-label="下一页" className="p-1.5 rounded hover:bg-slate-200 disabled:opacity-35">
            <ChevronRight className="w-4 h-4" />
          </button>
        </div>
      </div>
    </div>
  );
};
