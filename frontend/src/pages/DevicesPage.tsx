import React, { useCallback, useEffect, useState } from 'react';
import {
  ChevronLeft,
  ChevronRight,
  Copy,
  Edit2,
  KeyRound,
  PauseCircle,
  PlayCircle,
  Plus,
  RefreshCw,
  Search,
  Server,
  Wrench,
  X,
} from 'lucide-react';
import { api, formatRelative } from '../api/client';
import { useAuth } from '../context/AuthContext';
import { DeviceItem, PageResponse, PatchDevicePayload, RackItem } from '../types/index';

interface DevicesPageProps {
  initialRackId?: string;
  initialConnectivity?: string;
  onOpenDevice: (deviceId: string) => void;
  onToast: (msg: string) => void;
}

export const DevicesPage: React.FC<DevicesPageProps> = ({
  initialRackId,
  initialConnectivity,
  onOpenDevice,
  onToast,
}) => {
  const { isAdmin } = useAuth();
  const [data, setData] = useState<PageResponse<DeviceItem>>({ items: [], total: 0, page: 1, size: 15 });
  const [racks, setRacks] = useState<RackItem[]>([]);
  const [q, setQ] = useState('');
  const [rackId, setRackId] = useState(initialRackId ?? '');
  const [connectivity, setConnectivity] = useState(initialConnectivity ?? '');
  const [health, setHealth] = useState('');
  const [page, setPage] = useState(1);
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [createOpen, setCreateOpen] = useState(false);
  const [editingDevice, setEditingDevice] = useState<DeviceItem | null>(null);
  const [createdToken, setCreatedToken] = useState<{ name: string; token: string } | null>(null);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [modalError, setModalError] = useState<string | null>(null);

  const [form, setForm] = useState({
    name: '',
    rackId: '',
    unitRange: 'U1-U4',
    ipAddress: '',
    gpuModel: 'H100 SXM5',
    gpuCount: 8,
    driverVersion: '560.35.03',
    samplingIntervalSec: 1,
    offlineTimeoutSec: 30,
    notes: '',
  });

  const [editForm, setEditForm] = useState({
    rackId: '',
    unitRange: '',
    ipAddress: '',
    gpuModel: '',
    driverVersion: '',
    samplingIntervalSec: 1,
    offlineTimeoutSec: 30,
    notes: '',
  });

  useEffect(() => {
    const ctrl = new AbortController();
    api
      .get<RackItem[]>('/api/v1/racks', { signal: ctrl.signal })
      .then((res) => {
        if (!ctrl.signal.aborted) setRacks(res);
      })
      .catch(() => {});
    return () => ctrl.abort();
  }, []);

  const load = useCallback(
    async (signal?: AbortSignal) => {
      setLoading(true);
      const params = new URLSearchParams({ page: String(page), size: '15' });
      if (q.trim()) params.set('q', q.trim());
      if (rackId) params.set('rackId', rackId);
      if (connectivity) params.set('connectivityStatus', connectivity);
      if (health) params.set('healthStatus', health);
      try {
        const res = await api.get<PageResponse<DeviceItem>>(`/api/v1/devices?${params.toString()}`, { signal });
        if (signal?.aborted) return;
        setData(res);
        setLoadError(null);
      } catch (err) {
        if (signal?.aborted || (err instanceof DOMException && err.name === 'AbortError')) return;
        setLoadError(err instanceof Error ? err.message : '采集失败');
      } finally {
        if (!signal?.aborted) setLoading(false);
      }
    },
    [page, q, rackId, connectivity, health],
  );

  useEffect(() => {
    const ctrl = new AbortController();
    load(ctrl.signal);
    const t = window.setInterval(() => load(ctrl.signal), 8000);
    return () => {
      ctrl.abort();
      window.clearInterval(t);
    };
  }, [load]);

  // Keep selected IDs strictly scoped to the currently visible page items
  useEffect(() => {
    const currentIds = new Set(data.items.map((d) => d.id));
    setSelected((prev) => {
      if (prev.size === 0) return prev;
      const filtered = new Set([...prev].filter((id) => currentIds.has(id)));
      return filtered.size === prev.size ? prev : filtered;
    });
  }, [data.items]);

  useEffect(() => {
    if (!createOpen && !editingDevice && !createdToken) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        setCreateOpen(false);
        setEditingDevice(null);
        setCreatedToken(null);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [createOpen, editingDevice, createdToken]);

  const handleCreate = async (e: React.FormEvent) => {
    e.preventDefault();
    setModalError(null);
    try {
      const res = await api.post<{ device: DeviceItem; accessToken: string }>('/api/v1/devices', {
        ...form,
        rackId: form.rackId || null,
        gpuCount: Number(form.gpuCount),
        samplingIntervalSec: Number(form.samplingIntervalSec),
        offlineTimeoutSec: Number(form.offlineTimeoutSec),
      });
      setCreateOpen(false);
      setCreatedToken({ name: res.device.name, token: res.accessToken });
      onToast(`已创建设备 ${res.device.name}，请立即保存一次性 Token`);
      load();
    } catch (err) {
      setModalError(err instanceof Error ? err.message : '创建失败');
    }
  };

  const openEdit = (d: DeviceItem) => {
    setEditingDevice(d);
    setEditForm({
      rackId: d.rackId ?? '',
      unitRange: d.unitRange ?? '',
      ipAddress: d.ipAddress ?? '',
      gpuModel: d.gpuModel,
      driverVersion: d.driverVersion ?? '',
      samplingIntervalSec: d.samplingIntervalSec,
      offlineTimeoutSec: d.offlineTimeoutSec,
      notes: d.notes ?? '',
    });
    setModalError(null);
  };

  const handleUpdate = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!editingDevice) return;
    setModalError(null);
    const clearRack = Boolean(editingDevice.rackId && !editForm.rackId);
    const payload: PatchDevicePayload = {
      rackId: editForm.rackId || null,
      clearRack,
      unitRange: editForm.unitRange,
      ipAddress: editForm.ipAddress,
      gpuModel: editForm.gpuModel,
      driverVersion: editForm.driverVersion,
      samplingIntervalSec: Number(editForm.samplingIntervalSec),
      offlineTimeoutSec: Number(editForm.offlineTimeoutSec),
      notes: editForm.notes,
    };
    try {
      await api.patch(`/api/v1/devices/${editingDevice.id}`, payload);
      onToast(`已更新设备 ${editingDevice.name}`);
      setEditingDevice(null);
      load();
    } catch (err) {
      setModalError(err instanceof Error ? err.message : '更新失败');
    }
  };

  const handleBatchMonitoring = async (monitoringStatus: 'ENABLED' | 'DISABLED') => {
    if (selected.size === 0) return;
    try {
      await api.post('/api/v1/devices/batch-monitoring', {
        deviceIds: Array.from(selected),
        monitoringStatus,
      });
      onToast(`已将 ${selected.size} 台设备${monitoringStatus === 'ENABLED' ? '启用监控' : '停用监控'}`);
      setSelected(new Set());
      load();
    } catch (err) {
      onToast(err instanceof Error ? err.message : '操作失败');
    }
  };

  const allPageSelected = data.items.length > 0 && data.items.every((d) => selected.has(d.id));

  const toggleAll = () => {
    if (allPageSelected) {
      setSelected(new Set());
    } else {
      setSelected(new Set(data.items.map((d) => d.id)));
    }
  };

  const totalPages = Math.max(1, Math.ceil(data.total / data.size));

  return (
    <div className="space-y-3 animate-fade-in">
      <div className="tb-card overflow-hidden">
        <div className="p-4 border-b border-slate-200 flex flex-wrap items-center justify-between gap-3">
          <div className="flex items-center gap-2.5 flex-wrap">
            <Server className="w-5 h-5 text-[#305680]" />
            <h2 className="text-[16px] font-medium text-slate-800">GPU 服务器</h2>
            <span className="text-[12px] text-slate-600 bg-slate-100 px-2 py-0.5 rounded font-mono">
              共 {data.total} 台
            </span>

            {isAdmin && selected.size > 0 && (
              <div className="flex items-center gap-1.5 ml-2 pl-2 border-l border-slate-200">
                <span className="text-[12px] text-slate-600">已选 {selected.size} 台：</span>
                <button
                  onClick={() => handleBatchMonitoring('ENABLED')}
                  className="inline-flex items-center gap-1 px-2.5 py-1 rounded bg-emerald-50 text-emerald-700 border border-emerald-200 text-[12px] hover:bg-emerald-100"
                >
                  <PlayCircle className="w-3.5 h-3.5" /> 启用监控
                </button>
                <button
                  onClick={() => handleBatchMonitoring('DISABLED')}
                  className="inline-flex items-center gap-1 px-2.5 py-1 rounded bg-amber-50 text-amber-800 border border-amber-200 text-[12px] hover:bg-amber-100"
                >
                  <PauseCircle className="w-3.5 h-3.5" /> 停用监控
                </button>
              </div>
            )}
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <div className="relative">
              <Search className="w-4 h-4 text-slate-400 absolute left-2.5 top-1/2 -translate-y-1/2" />
              <input
                value={q}
                onChange={(e) => {
                  setQ(e.target.value);
                  setPage(1);
                }}
                placeholder="搜索设备 / IP / 型号..."
                className="pl-8 pr-3 py-1.5 text-[13px] border border-slate-300 rounded w-48 focus:outline-none focus:border-[#305680]"
              />
            </div>
            <select
              value={rackId}
              onChange={(e) => {
                setRackId(e.target.value);
                setPage(1);
              }}
              className="px-2.5 py-1.5 text-[13px] border border-slate-300 rounded bg-white"
            >
              <option value="">全部机柜</option>
              {racks.map((r) => (
                <option key={r.id} value={r.id}>
                  {r.code} ({r.room})
                </option>
              ))}
            </select>
            <select
              value={connectivity}
              onChange={(e) => {
                setConnectivity(e.target.value);
                setPage(1);
              }}
              className="px-2.5 py-1.5 text-[13px] border border-slate-300 rounded bg-white"
            >
              <option value="">全部连接态</option>
              <option value="ONLINE">在线</option>
              <option value="OFFLINE">离线</option>
              <option value="UNKNOWN">未上报</option>
            </select>
            <select
              value={health}
              onChange={(e) => {
                setHealth(e.target.value);
                setPage(1);
              }}
              className="px-2.5 py-1.5 text-[13px] border border-slate-300 rounded bg-white"
            >
              <option value="">全部健康态</option>
              <option value="CRITICAL">严重过温</option>
              <option value="WARNING">温升预警</option>
              <option value="NORMAL">正常</option>
            </select>
            <button
              onClick={() => load()}
              className="p-1.5 rounded border border-slate-300 hover:bg-slate-50 text-slate-600"
              title="刷新"
              aria-label="刷新设备列表"
            >
              <RefreshCw className={`w-4 h-4 ${loading ? 'animate-spin' : ''}`} />
            </button>
            {isAdmin && (
              <button
                onClick={() => {
                  setForm({
                    name: '',
                    rackId: racks[0]?.id ?? '',
                    unitRange: 'U1-U4',
                    ipAddress: '',
                    gpuModel: 'H100 SXM5',
                    gpuCount: 8,
                    driverVersion: '560.35.03',
                    samplingIntervalSec: 1,
                    offlineTimeoutSec: 30,
                    notes: '',
                  });
                  setModalError(null);
                  setCreateOpen(true);
                }}
                className="inline-flex items-center gap-1 px-3 py-1.5 rounded bg-[#305680] hover:bg-[#527dad] text-white text-[13px] font-medium"
              >
                <Plus className="w-4 h-4" /> 新增设备
              </button>
            )}
          </div>
        </div>

        {loadError && (
          <div
            role="alert"
            className="mx-4 mt-3 p-3 rounded bg-red-50 border border-red-200 text-red-700 text-[12px] flex items-center justify-between"
          >
            <span>采集失败：{loadError}</span>
            <button onClick={() => load()} className="px-2.5 py-0.5 rounded bg-white border border-red-300">
              重试
            </button>
          </div>
        )}

        <div className="overflow-x-auto">
          <table className="w-full text-[13px] min-w-[980px]">
            <thead className="bg-slate-50 border-b border-slate-200 text-slate-600 text-left text-[12px] whitespace-nowrap">
              <tr>
                {isAdmin && (
                  <th className="px-4 py-3 w-10">
                    <input type="checkbox" aria-label="全选当前页" checked={allPageSelected} onChange={toggleAll} />
                  </th>
                )}
                <th className="px-4 py-3 font-medium">设备名称 / IP</th>
                <th className="px-4 py-3 font-medium">机柜 / 规格</th>
                <th className="px-4 py-3 font-medium">连接态</th>
                <th className="px-4 py-3 font-medium">健康态</th>
                <th className="px-4 py-3 font-medium">监控态</th>
                <th className="px-4 py-3 font-medium text-right">最高卡温</th>
                <th className="px-4 py-3 font-medium text-right">最大斜率</th>
                <th className="px-4 py-3 font-medium text-right">GPU 总功耗</th>
                <th className="px-4 py-3 font-medium">最近上报</th>
                {isAdmin && <th className="px-4 py-3 font-medium text-right">操作</th>}
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-100">
              {data.items.length === 0 ? (
                <tr>
                  <td colSpan={isAdmin ? 11 : 9} className="px-4 py-12 text-center text-slate-500">
                    {loadError
                      ? '设备列表采集失败，请点击重试'
                      : loading
                      ? '正在加载 GPU 设备...'
                      : '暂无 GPU 设备，点击右上角「新增设备」创建'}
                  </td>
                </tr>
              ) : (
                data.items.map((d) => {
                  const connBadge =
                    d.connectivityStatus === 'ONLINE'
                      ? 'bg-emerald-50 text-emerald-700 border-emerald-200'
                      : d.connectivityStatus === 'OFFLINE'
                      ? 'bg-slate-200 text-slate-700 border-slate-300'
                      : 'bg-slate-100 text-slate-600 border-slate-200';
                  const connLabel =
                    d.connectivityStatus === 'ONLINE' ? '在线' : d.connectivityStatus === 'OFFLINE' ? '离线' : '未上报';

                  const healthBadge =
                    d.healthStatus === 'CRITICAL'
                      ? 'bg-[rgba(209,39,48,0.1)] text-[rgb(209,39,48)] border-[rgba(209,39,48,0.28)]'
                      : d.healthStatus === 'WARNING'
                      ? 'bg-[rgba(246,103,22,0.1)] text-[rgb(246,103,22)] border-[rgba(246,103,22,0.3)]'
                      : d.healthStatus === 'NORMAL'
                      ? 'bg-emerald-50 text-emerald-700 border-emerald-200'
                      : 'bg-slate-100 text-slate-600 border-slate-200';
                  const healthLabel =
                    d.healthStatus === 'CRITICAL'
                      ? '严重'
                      : d.healthStatus === 'WARNING'
                      ? '预警'
                      : d.healthStatus === 'NORMAL'
                      ? '正常'
                      : '未知';

                  return (
                    <tr key={d.id} onClick={() => onOpenDevice(d.id)} className="hover:bg-[#305680]/[0.04] cursor-pointer">
                      {isAdmin && (
                        <td className="px-4 py-3" onClick={(e) => e.stopPropagation()}>
                          <input
                            type="checkbox"
                            aria-label={`选择设备 ${d.name}`}
                            checked={selected.has(d.id)}
                            onChange={() => {
                              const next = new Set(selected);
                              if (next.has(d.id)) next.delete(d.id);
                              else next.add(d.id);
                              setSelected(next);
                            }}
                          />
                        </td>
                      )}
                      <td className="px-4 py-3 whitespace-nowrap">
                        <div className="font-mono font-medium text-[#305680]">{d.name}</div>
                        <div className="text-[11px] font-mono text-slate-500">{d.ipAddress || '-'}</div>
                      </td>
                      <td className="px-4 py-3 whitespace-nowrap">
                        <div className="text-slate-800">
                          {d.rackCode ?? '未分配'} {d.unitRange ? `(${d.unitRange})` : ''}
                        </div>
                        <div className="text-[11px] text-slate-500">
                          {d.gpuCount}× {d.gpuModel}
                        </div>
                      </td>
                      <td className="px-4 py-3 whitespace-nowrap">
                        <span className={`px-2 py-0.5 rounded border text-[11px] font-medium whitespace-nowrap ${connBadge}`}>
                          {connLabel}
                        </span>
                      </td>
                      <td className="px-4 py-3 whitespace-nowrap">
                        <span className={`px-2 py-0.5 rounded border text-[11px] font-medium whitespace-nowrap ${healthBadge}`}>
                          {healthLabel}
                        </span>
                      </td>
                      <td className="px-4 py-3 whitespace-nowrap text-[11px]">
                        {d.monitoringStatus === 'MAINTENANCE' ? (
                          <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded bg-indigo-50 text-indigo-700 border border-indigo-200 whitespace-nowrap">
                            <Wrench className="w-3 h-3" /> 维护期
                          </span>
                        ) : d.monitoringStatus === 'DISABLED' ? (
                          <span className="px-2 py-0.5 rounded bg-slate-100 text-slate-600 whitespace-nowrap">已停用</span>
                        ) : (
                          <span className="text-slate-600 whitespace-nowrap">监控中</span>
                        )}
                      </td>
                      <td className="px-4 py-3 text-right font-mono whitespace-nowrap">
                        {d.maxTempC !== null && d.maxTempC !== undefined ? (
                          <span className={d.maxTempC >= 85 ? 'text-[rgb(209,39,48)] font-medium' : 'text-slate-800'}>
                            {d.maxTempC.toFixed(1)}°C
                          </span>
                        ) : (
                          '--'
                        )}
                      </td>
                      <td className="px-4 py-3 text-right font-mono whitespace-nowrap text-slate-600">
                        {d.maxSlope !== null && d.maxSlope !== undefined
                          ? `${d.maxSlope >= 0 ? '+' : ''}${d.maxSlope.toFixed(2)}/s`
                          : '--'}
                      </td>
                      <td className="px-4 py-3 text-right font-mono whitespace-nowrap text-slate-700">
                        {d.totalGpuPowerW !== null && d.totalGpuPowerW !== undefined ? `${d.totalGpuPowerW} W` : '--'}
                      </td>
                      <td className="px-4 py-3 text-[12px] text-slate-500 whitespace-nowrap">
                        {formatRelative(d.lastReceivedAt)}
                      </td>
                      {isAdmin && (
                        <td className="px-4 py-3 text-right whitespace-nowrap" onClick={(e) => e.stopPropagation()}>
                          <button
                            onClick={() => openEdit(d)}
                            className="p-1.5 rounded hover:bg-slate-100 text-[#305680]"
                            title="编辑设备"
                            aria-label={`编辑设备 ${d.name}`}
                          >
                            <Edit2 className="w-4 h-4" />
                          </button>
                        </td>
                      )}
                    </tr>
                  );
                })
              )}
            </tbody>
          </table>
        </div>

        <div className="px-4 py-3 border-t border-slate-200 flex items-center justify-between text-[12px] text-slate-600 bg-slate-50/50">
          <span>
            第 {page} / {totalPages} 页 · 共 {data.total} 条
          </span>
          <div className="flex items-center gap-1">
            <button
              disabled={page <= 1}
              onClick={() => setPage((p) => p - 1)}
              aria-label="上一页"
              className="p-1.5 rounded hover:bg-slate-200 disabled:opacity-35"
            >
              <ChevronLeft className="w-4 h-4" />
            </button>
            <button
              disabled={page >= totalPages}
              onClick={() => setPage((p) => p + 1)}
              aria-label="下一页"
              className="p-1.5 rounded hover:bg-slate-200 disabled:opacity-35"
            >
              <ChevronRight className="w-4 h-4" />
            </button>
          </div>
        </div>
      </div>

      {/* Create Device Modal */}
      {createOpen && (
        <div className="fixed inset-0 z-50 bg-black/40 flex items-center justify-center p-4">
          <div role="dialog" aria-modal="true" aria-labelledby="create-device-title" className="bg-white rounded shadow-xl w-full max-w-[520px] overflow-hidden animate-fade-in">
            <div className="bg-[#305680] text-white px-5 py-3.5 flex items-center justify-between">
              <span id="create-device-title" className="font-medium">新增 GPU 服务器</span>
              <button onClick={() => setCreateOpen(false)} aria-label="关闭弹窗" className="p-1 rounded hover:bg-white/15">
                <X className="w-4 h-4" />
              </button>
            </div>
            <form onSubmit={handleCreate} className="p-5 space-y-3 text-[13px]">
              {modalError && <div className="p-2.5 rounded bg-red-50 text-red-700 border border-red-200 text-[12px]">{modalError}</div>}
              <div className="grid grid-cols-2 gap-3">
                <div>
                  <label className="block text-[12px] text-slate-600 mb-1">设备名称 *</label>
                  <input required value={form.name} onChange={(e) => setForm({ ...form, name: e.target.value })} placeholder="如 GPU-A01-01" className="w-full px-3 py-1.5 border border-slate-300 rounded" />
                </div>
                <div>
                  <label className="block text-[12px] text-slate-600 mb-1">所属机柜</label>
                  <select value={form.rackId} onChange={(e) => setForm({ ...form, rackId: e.target.value })} className="w-full px-2 py-1.5 border border-slate-300 rounded bg-white">
                    <option value="">暂不绑定</option>
                    {racks.map((r) => (
                      <option key={r.id} value={r.id}>
                        {r.code} · {r.name}
                      </option>
                    ))}
                  </select>
                </div>
              </div>
              <div className="grid grid-cols-2 gap-3">
                <div>
                  <label className="block text-[12px] text-slate-600 mb-1">管理 IP</label>
                  <input value={form.ipAddress} onChange={(e) => setForm({ ...form, ipAddress: e.target.value })} placeholder="10.18.1.10" className="w-full px-3 py-1.5 border border-slate-300 rounded" />
                </div>
                <div>
                  <label className="block text-[12px] text-slate-600 mb-1">U 位范围</label>
                  <input value={form.unitRange} onChange={(e) => setForm({ ...form, unitRange: e.target.value })} placeholder="U1-U4" className="w-full px-3 py-1.5 border border-slate-300 rounded" />
                </div>
              </div>
              <div className="grid grid-cols-3 gap-3">
                <div>
                  <label className="block text-[12px] text-slate-600 mb-1">GPU 型号</label>
                  <input value={form.gpuModel} onChange={(e) => setForm({ ...form, gpuModel: e.target.value })} className="w-full px-3 py-1.5 border border-slate-300 rounded" />
                </div>
                <div>
                  <label className="block text-[12px] text-slate-600 mb-1">GPU 卡数</label>
                  <input type="number" min="1" max="16" value={form.gpuCount} onChange={(e) => setForm({ ...form, gpuCount: Number(e.target.value) })} className="w-full px-3 py-1.5 border border-slate-300 rounded" />
                </div>
                <div>
                  <label className="block text-[12px] text-slate-600 mb-1">离线超时 (s)</label>
                  <input type="number" min="5" max="3600" value={form.offlineTimeoutSec} onChange={(e) => setForm({ ...form, offlineTimeoutSec: Number(e.target.value) })} className="w-full px-3 py-1.5 border border-slate-300 rounded" />
                </div>
              </div>
              <div className="flex justify-end gap-2 pt-2">
                <button type="button" onClick={() => setCreateOpen(false)} className="px-4 py-1.5 rounded border border-slate-300 text-slate-700">取消</button>
                <button type="submit" className="px-4 py-1.5 rounded bg-[#305680] hover:bg-[#527dad] text-white font-medium">创建并生成凭据</button>
              </div>
            </form>
          </div>
        </div>
      )}

      {/* Edit Device Modal */}
      {editingDevice && (
        <div className="fixed inset-0 z-50 bg-black/40 flex items-center justify-center p-4">
          <div role="dialog" aria-modal="true" aria-labelledby="edit-device-title" className="bg-white rounded shadow-xl w-full max-w-[520px] overflow-hidden animate-fade-in">
            <div className="bg-[#305680] text-white px-5 py-3.5 flex items-center justify-between">
              <span id="edit-device-title" className="font-medium font-mono">编辑设备：{editingDevice.name}</span>
              <button onClick={() => setEditingDevice(null)} aria-label="关闭编辑弹窗" className="p-1 rounded hover:bg-white/15">
                <X className="w-4 h-4" />
              </button>
            </div>
            <form onSubmit={handleUpdate} className="p-5 space-y-3 text-[13px]">
              {modalError && <div className="p-2.5 rounded bg-red-50 text-red-700 border border-red-200 text-[12px]">{modalError}</div>}
              <div className="grid grid-cols-2 gap-3">
                <div>
                  <label htmlFor="edit-rack" className="block text-[12px] text-slate-600 mb-1">所属机柜</label>
                  <select
                    id="edit-rack"
                    value={editForm.rackId}
                    onChange={(e) => setEditForm({ ...editForm, rackId: e.target.value })}
                    className="w-full px-2 py-1.5 border border-slate-300 rounded bg-white"
                  >
                    <option value="">暂不绑定 / 清除机柜</option>
                    {racks.map((r) => (
                      <option key={r.id} value={r.id}>
                        {r.code} · {r.name}
                      </option>
                    ))}
                  </select>
                </div>
                <div>
                  <label className="block text-[12px] text-slate-600 mb-1">U 位范围</label>
                  <input value={editForm.unitRange} onChange={(e) => setEditForm({ ...editForm, unitRange: e.target.value })} className="w-full px-3 py-1.5 border border-slate-300 rounded" />
                </div>
              </div>
              <div className="grid grid-cols-2 gap-3">
                <div>
                  <label className="block text-[12px] text-slate-600 mb-1">管理 IP</label>
                  <input value={editForm.ipAddress} onChange={(e) => setEditForm({ ...editForm, ipAddress: e.target.value })} className="w-full px-3 py-1.5 border border-slate-300 rounded" />
                </div>
                <div>
                  <label className="block text-[12px] text-slate-600 mb-1">GPU 型号</label>
                  <input value={editForm.gpuModel} onChange={(e) => setEditForm({ ...editForm, gpuModel: e.target.value })} className="w-full px-3 py-1.5 border border-slate-300 rounded" />
                </div>
              </div>
              <div className="grid grid-cols-3 gap-3">
                <div>
                  <label className="block text-[12px] text-slate-600 mb-1">驱动版本</label>
                  <input value={editForm.driverVersion} onChange={(e) => setEditForm({ ...editForm, driverVersion: e.target.value })} className="w-full px-3 py-1.5 border border-slate-300 rounded" />
                </div>
                <div>
                  <label className="block text-[12px] text-slate-600 mb-1">采样周期 (s)</label>
                  <input type="number" min="1" max="60" value={editForm.samplingIntervalSec} onChange={(e) => setEditForm({ ...editForm, samplingIntervalSec: Number(e.target.value) })} className="w-full px-3 py-1.5 border border-slate-300 rounded" />
                </div>
                <div>
                  <label className="block text-[12px] text-slate-600 mb-1">离线超时 (s)</label>
                  <input type="number" min="5" max="3600" value={editForm.offlineTimeoutSec} onChange={(e) => setEditForm({ ...editForm, offlineTimeoutSec: Number(e.target.value) })} className="w-full px-3 py-1.5 border border-slate-300 rounded" />
                </div>
              </div>
              <div>
                <label className="block text-[12px] text-slate-600 mb-1">备注</label>
                <textarea rows={2} value={editForm.notes} onChange={(e) => setEditForm({ ...editForm, notes: e.target.value })} className="w-full px-3 py-1.5 border border-slate-300 rounded" />
              </div>
              <div className="flex justify-end gap-2 pt-2">
                <button type="button" onClick={() => setEditingDevice(null)} className="px-4 py-1.5 rounded border border-slate-300 text-slate-700">取消</button>
                <button type="submit" className="px-4 py-1.5 rounded bg-[#305680] hover:bg-[#527dad] text-white font-medium">保存变更</button>
              </div>
            </form>
          </div>
        </div>
      )}

      {/* One-time Plaintext Token Reveal Modal */}
      {createdToken && (
        <div className="fixed inset-0 z-50 bg-black/45 flex items-center justify-center p-4">
          <div role="dialog" aria-modal="true" aria-labelledby="token-reveal-title" className="bg-white rounded shadow-xl w-full max-w-[520px] overflow-hidden animate-fade-in">
            <div className="bg-emerald-700 text-white px-5 py-3.5 flex items-center justify-between">
              <span id="token-reveal-title" className="font-medium inline-flex items-center gap-2"><KeyRound className="w-4 h-4" /> 设备凭据已生成（仅展示一次）</span>
              <button onClick={() => setCreatedToken(null)} aria-label="关闭凭据弹窗" className="p-1 rounded hover:bg-white/15"><X className="w-4 h-4" /></button>
            </div>
            <div className="p-5 space-y-3 text-[13px]">
              <p className="text-slate-700">服务器 <strong className="font-mono">{createdToken.name}</strong> 已创建。系统仅保存 Token 摘要，关闭后无法再次查看明文：</p>
              <div className="flex items-center gap-2 bg-slate-100 border border-slate-300 rounded p-2.5 font-mono text-[12px]">
                <span className="flex-1 break-all">{createdToken.token}</span>
                <button
                  onClick={() => {
                    navigator.clipboard?.writeText(createdToken.token);
                    onToast('已复制 Access Token');
                  }}
                  className="px-2.5 py-1 rounded bg-[#305680] text-white text-[11px] inline-flex items-center gap-1 shrink-0"
                >
                  <Copy className="w-3.5 h-3.5" /> 复制
                </button>
              </div>
              <div className="flex justify-end pt-2">
                <button onClick={() => setCreatedToken(null)} className="px-4 py-1.5 rounded bg-[#305680] text-white">我已妥善保存</button>
              </div>
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
