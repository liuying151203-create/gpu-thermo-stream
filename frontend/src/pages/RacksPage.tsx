import React, { useCallback, useEffect, useState } from 'react';
import { Boxes, Edit2, Plus, RefreshCw, Trash2, X } from 'lucide-react';
import { api } from '../api/client';
import { useAuth } from '../context/AuthContext';
import { COOLING_LABELS, RackItem } from '../types/index';

interface RacksPageProps {
  onOpenRackDevices: (rackId: string) => void;
  onToast: (msg: string) => void;
}

export const RacksPage: React.FC<RacksPageProps> = ({ onOpenRackDevices, onToast }) => {
  const { isAdmin } = useAuth();
  const [racks, setRacks] = useState<RackItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<RackItem | null>(null);
  const [form, setForm] = useState({
    code: '',
    name: '',
    room: 'DC-A',
    ratedPowerKw: 40,
    coolingType: 'LIQUID' as 'AIR' | 'LIQUID' | 'HYBRID',
    totalUnits: 42,
    notes: '',
  });
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async (signal?: AbortSignal) => {
    setLoading(true);
    try {
      const data = await api.get<RackItem[]>('/api/v1/racks', { signal });
      if (signal?.aborted) return;
      setRacks(data);
      setLoadError(null);
    } catch (err) {
      if (signal?.aborted || (err instanceof DOMException && err.name === 'AbortError')) return;
      setLoadError(err instanceof Error ? err.message : '采集失败');
    } finally {
      if (!signal?.aborted) setLoading(false);
    }
  }, []);

  useEffect(() => {
    const ctrl = new AbortController();
    load(ctrl.signal);
    return () => ctrl.abort();
  }, [load]);

  useEffect(() => {
    if (!modalOpen) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setModalOpen(false);
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [modalOpen]);

  const openCreate = () => {
    setEditing(null);
    setForm({ code: '', name: '', room: 'DC-A', ratedPowerKw: 40, coolingType: 'LIQUID', totalUnits: 42, notes: '' });
    setError(null);
    setModalOpen(true);
  };

  const openEdit = (r: RackItem) => {
    setEditing(r);
    setForm({
      code: r.code,
      name: r.name,
      room: r.room,
      ratedPowerKw: r.ratedPowerKw,
      coolingType: r.coolingType,
      totalUnits: r.totalUnits,
      notes: r.notes ?? '',
    });
    setError(null);
    setModalOpen(true);
  };

  const handleSave = async (e: React.FormEvent) => {
    e.preventDefault();
    setError(null);
    try {
      if (editing) {
        await api.patch(`/api/v1/racks/${editing.id}`, {
          name: form.name,
          room: form.room,
          ratedPowerKw: Number(form.ratedPowerKw),
          coolingType: form.coolingType,
          totalUnits: Number(form.totalUnits),
          notes: form.notes,
        });
        onToast(`已更新机柜 ${editing.code}`);
      } else {
        await api.post('/api/v1/racks', {
          ...form,
          ratedPowerKw: Number(form.ratedPowerKw),
          totalUnits: Number(form.totalUnits),
        });
        onToast(`已创建机柜 ${form.code.toUpperCase()}`);
      }
      setModalOpen(false);
      load();
    } catch (err) {
      setError(err instanceof Error ? err.message : '保存失败');
    }
  };

  const handleArchive = async (r: RackItem) => {
    if (!window.confirm(`确定归档机柜 ${r.code} 吗？（存在绑定设备时将被拦截）`)) return;
    try {
      await api.del(`/api/v1/racks/${r.id}`);
      onToast(`已归档机柜 ${r.code}`);
      load();
    } catch (err) {
      onToast(err instanceof Error ? err.message : '归档失败');
    }
  };

  return (
    <div className="space-y-4 animate-fade-in">
      <div className="tb-card p-4 flex flex-wrap items-center justify-between gap-3">
        <div>
          <h2 className="text-[16px] font-medium text-slate-800 flex items-center gap-2">
            <Boxes className="w-5 h-5 text-[#305680]" />
            机柜资产列表
          </h2>
          <p className="text-[12px] text-slate-500 mt-0.5">
            功耗利用率口径为「下属 GPU 合计功耗 / 机柜额定功率」（未接入 PDU 整柜电力前仅作热负载参考）
          </p>
        </div>
        <div className="flex items-center gap-2">
          <button
            onClick={() => load()}
            className="p-2 rounded border border-slate-300 hover:bg-slate-50 text-slate-600"
            title="刷新"
            aria-label="刷新机柜列表"
          >
            <RefreshCw className={`w-4 h-4 ${loading ? 'animate-spin' : ''}`} />
          </button>
          {isAdmin && (
            <button
              onClick={openCreate}
              className="inline-flex items-center gap-1.5 px-3.5 py-2 rounded bg-[#305680] hover:bg-[#527dad] text-white text-[13px] font-medium"
            >
              <Plus className="w-4 h-4" /> 新增机柜
            </button>
          )}
        </div>
      </div>

      {loadError && (
        <div
          role="alert"
          className="p-3 rounded bg-red-50 border border-red-200 text-red-700 text-[13px] flex items-center justify-between"
        >
          <span>采集失败：{loadError}</span>
          <button onClick={() => load()} className="px-2.5 py-1 rounded bg-white border border-red-300 text-[12px]">
            重试
          </button>
        </div>
      )}

      {!loadError && loading && racks.length === 0 ? (
        <div className="tb-card p-10 text-center text-slate-500 text-[13px]">正在加载机柜资产...</div>
      ) : !loadError && racks.length === 0 ? (
        <div className="tb-card p-10 text-center text-slate-500 text-[13px]">暂无机柜资产</div>
      ) : (
        <div className="grid grid-cols-1 md:grid-cols-2 xl:grid-cols-3 gap-4">
          {racks.map((r) => (
            <div key={r.id} className="tb-card p-4 flex flex-col gap-3">
              <div className="flex items-start justify-between gap-2">
                <div className="min-w-0">
                  <button
                    onClick={() => onOpenRackDevices(r.id)}
                    className="text-[16px] font-medium font-mono text-[#305680] hover:underline"
                  >
                    {r.code}
                  </button>
                  <div className="text-[13px] text-slate-700 truncate">{r.name}</div>
                  <div className="text-[11px] text-slate-500 mt-0.5">
                    机房 {r.room} · {COOLING_LABELS[r.coolingType] ?? r.coolingType} · {r.totalUnits}U · 额定 {r.ratedPowerKw} kW
                  </div>
                </div>
                {isAdmin && (
                  <div className="flex items-center gap-1 shrink-0">
                    <button onClick={() => openEdit(r)} className="p-1.5 rounded hover:bg-slate-100 text-slate-600" title="编辑" aria-label={`编辑机柜 ${r.code}`}>
                      <Edit2 className="w-4 h-4" />
                    </button>
                    <button onClick={() => handleArchive(r)} className="p-1.5 rounded hover:bg-red-50 text-red-600" title="归档" aria-label={`归档机柜 ${r.code}`}>
                      <Trash2 className="w-4 h-4" />
                    </button>
                  </div>
                )}
              </div>

              <div className="grid grid-cols-3 gap-2 text-center bg-slate-50 rounded p-2.5 border border-slate-200/80 text-[12px]">
                <div>
                  <div className="text-slate-500 text-[11px]">在线 / 总数</div>
                  <div className="font-mono font-medium text-slate-800 mt-0.5">
                    {r.onlineCount} / {r.deviceCount}
                  </div>
                </div>
                <div>
                  <div className="text-slate-500 text-[11px]">最高卡温</div>
                  <div className={`font-mono font-medium mt-0.5 ${r.maxTempC !== null && r.maxTempC >= 85 ? 'text-[rgb(209,39,48)]' : 'text-slate-800'}`}>
                    {r.maxTempC !== null && r.maxTempC !== undefined ? `${r.maxTempC}°C` : '--'}
                  </div>
                </div>
                <div>
                  <div className="text-slate-500 text-[11px]">活跃告警</div>
                  <div className={`font-mono font-medium mt-0.5 ${r.activeAlarmCount > 0 ? 'text-[rgb(246,103,22)]' : 'text-emerald-700'}`}>
                    {r.activeAlarmCount}
                  </div>
                </div>
              </div>

              <div>
                {(() => {
                  const hasReportedPower =
                    r.totalGpuPowerW !== null &&
                    r.totalGpuPowerW !== undefined &&
                    (r.totalGpuPowerW > 0 || (r.deviceCount > 0 && r.maxTempC !== null));
                  const utilPct =
                    hasReportedPower && r.gpuPowerUtilizationPct !== null && r.gpuPowerUtilizationPct !== undefined
                      ? r.gpuPowerUtilizationPct
                      : null;
                  return (
                    <>
                      <div className="flex justify-between text-[11px] text-slate-600 mb-1">
                        <span>
                          GPU 合计功耗：{hasReportedPower ? `${(r.totalGpuPowerW! / 1000).toFixed(2)} kW` : '--'}
                        </span>
                        <span className="font-mono">{utilPct !== null ? `${utilPct.toFixed(1)}%` : '--'}</span>
                      </div>
                      <div className="h-2 rounded-full bg-slate-200 overflow-hidden">
                        <div
                          className={`h-full rounded-full transition-all ${
                            (utilPct ?? 0) >= 85
                              ? 'bg-[rgb(209,39,48)]'
                              : (utilPct ?? 0) >= 65
                              ? 'bg-[rgb(246,103,22)]'
                              : 'bg-[#305680]'
                          }`}
                          style={{ width: `${utilPct !== null ? Math.min(100, utilPct) : 0}%` }}
                        />
                      </div>
                    </>
                  );
                })()}
              </div>

              {r.notes && <div className="text-[11px] text-slate-500 truncate">{r.notes}</div>}
            </div>
          ))}
        </div>
      )}

      {modalOpen && (
        <div className="fixed inset-0 z-50 bg-black/40 flex items-center justify-center p-4">
          <div role="dialog" aria-modal="true" aria-labelledby="rack-modal-title" className="bg-white rounded shadow-xl w-full max-w-[460px] overflow-hidden animate-fade-in">
            <div className="bg-[#305680] text-white px-5 py-3.5 flex items-center justify-between">
              <span id="rack-modal-title" className="font-medium">{editing ? `编辑机柜 ${editing.code}` : '新增机柜'}</span>
              <button onClick={() => setModalOpen(false)} aria-label="关闭机柜弹窗" className="p-1 rounded hover:bg-white/15">
                <X className="w-4 h-4" />
              </button>
            </div>
            <form onSubmit={handleSave} className="p-5 space-y-3 text-[13px]">
              {error && <div className="p-2.5 rounded bg-red-50 text-red-700 border border-red-200 text-[12px]">{error}</div>}
              <div className="grid grid-cols-2 gap-3">
                <div>
                  <label className="block text-[12px] text-slate-600 mb-1">机柜编号 *</label>
                  <input
                    required
                    disabled={Boolean(editing)}
                    value={form.code}
                    onChange={(e) => setForm({ ...form, code: e.target.value })}
                    placeholder="如 A04"
                    className="w-full px-3 py-1.5 border border-slate-300 rounded disabled:bg-slate-100"
                  />
                </div>
                <div>
                  <label className="block text-[12px] text-slate-600 mb-1">所属机房 *</label>
                  <input
                    required
                    value={form.room}
                    onChange={(e) => setForm({ ...form, room: e.target.value })}
                    className="w-full px-3 py-1.5 border border-slate-300 rounded"
                  />
                </div>
              </div>
              <div>
                <label className="block text-[12px] text-slate-600 mb-1">机柜名称 *</label>
                <input
                  required
                  value={form.name}
                  onChange={(e) => setForm({ ...form, name: e.target.value })}
                  placeholder="如 算力机柜 A04"
                  className="w-full px-3 py-1.5 border border-slate-300 rounded"
                />
              </div>
              <div className="grid grid-cols-3 gap-3">
                <div>
                  <label className="block text-[12px] text-slate-600 mb-1">额定功率 (kW)</label>
                  <input
                    type="number"
                    min="1"
                    step="0.5"
                    required
                    value={form.ratedPowerKw}
                    onChange={(e) => setForm({ ...form, ratedPowerKw: Number(e.target.value) })}
                    className="w-full px-3 py-1.5 border border-slate-300 rounded"
                  />
                </div>
                <div>
                  <label className="block text-[12px] text-slate-600 mb-1">冷却方式</label>
                  <select
                    value={form.coolingType}
                    onChange={(e) => setForm({ ...form, coolingType: e.target.value as 'AIR' | 'LIQUID' | 'HYBRID' })}
                    className="w-full px-2 py-1.5 border border-slate-300 rounded bg-white"
                  >
                    <option value="AIR">风冷</option>
                    <option value="LIQUID">液冷</option>
                    <option value="HYBRID">混合制冷</option>
                  </select>
                </div>
                <div>
                  <label className="block text-[12px] text-slate-600 mb-1">总 U 位</label>
                  <input
                    type="number"
                    min="1"
                    value={form.totalUnits}
                    onChange={(e) => setForm({ ...form, totalUnits: Number(e.target.value) })}
                    className="w-full px-3 py-1.5 border border-slate-300 rounded"
                  />
                </div>
              </div>
              <div>
                <label className="block text-[12px] text-slate-600 mb-1">备注</label>
                <textarea
                  rows={2}
                  value={form.notes}
                  onChange={(e) => setForm({ ...form, notes: e.target.value })}
                  className="w-full px-3 py-1.5 border border-slate-300 rounded"
                />
              </div>
              <div className="flex justify-end gap-2 pt-2">
                <button type="button" onClick={() => setModalOpen(false)} className="px-4 py-1.5 rounded border border-slate-300 text-slate-700 hover:bg-slate-50">
                  取消
                </button>
                <button type="submit" className="px-4 py-1.5 rounded bg-[#305680] hover:bg-[#527dad] text-white font-medium">
                  保存
                </button>
              </div>
            </form>
          </div>
        </div>
      )}
    </div>
  );
};
