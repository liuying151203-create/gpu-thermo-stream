import React, { useEffect, useRef, useState } from 'react';
import {
  Activity,
  Bell,
  Boxes,
  Cpu,
  FileText,
  LayoutDashboard,
  LogOut,
  Menu,
  Server,
  SlidersHorizontal,
  User,
} from 'lucide-react';
import { NavPage } from '../types/index';
import { useAuth } from '../context/AuthContext';
import { formatRelative } from '../api/client';

interface ShellProps {
  page: NavPage;
  onNavigate: (page: NavPage) => void;
  activeAlarmCount: number;
  criticalCount: number;
  wsConnected: boolean;
  latestDataAt: number | null;
  children: React.ReactNode;
}

const ROLE_LABELS = {
  ADMIN: '管理员',
  OPERATOR: '值班运维',
  VIEWER: '只读',
};

const PAGE_META: Record<NavPage, { title: string; subtitle: string; icon: React.ReactNode }> = {
  dashboard: { title: '监控总览', subtitle: '智算中心实时热态势与告警下钻', icon: <LayoutDashboard className="w-5 h-5" /> },
  racks: { title: '机柜管理', subtitle: '机柜资产、额定功率与设备聚合视图', icon: <Boxes className="w-5 h-5" /> },
  devices: { title: 'GPU 设备', subtitle: '设备管理、访问凭据与卡级实时遥测', icon: <Server className="w-5 h-5" /> },
  alarms: { title: '告警中心', subtitle: '告警生命周期处置、指派、导出与前后曲线', icon: <Bell className="w-5 h-5" /> },
  rules: { title: '告警规则', subtitle: '静态高温 / 温升斜率 / 心跳离线规则（设备 > 机柜 > 全局）', icon: <SlidersHorizontal className="w-5 h-5" /> },
  pipeline: { title: '处理链路', subtitle: '接入、队列消费、滑窗计算、落库与通知状态指标', icon: <Activity className="w-5 h-5" /> },
  audit: { title: '审计日志', subtitle: '关键运维操作记录与变更前后快照', icon: <FileText className="w-5 h-5" /> },
};

export const Shell: React.FC<ShellProps> = ({
  page,
  onNavigate,
  activeAlarmCount,
  criticalCount,
  wsConnected,
  latestDataAt,
  children,
}) => {
  const { user, isAdmin, logout } = useAuth();
  const [mobileMenuOpen, setMobileMenuOpen] = useState(false);
  const mainRef = useRef<HTMLElement>(null);
  const [, setTick] = useState(0);

  useEffect(() => {
    if (mainRef.current) mainRef.current.scrollTop = 0;
  }, [page]);

  useEffect(() => {
    const t = window.setInterval(() => setTick((x) => x + 1), 2000);
    return () => window.clearInterval(t);
  }, []);

  const dataAgeSec = latestDataAt !== null ? Math.floor((Date.now() - latestDataAt) / 1000) : null;
  const isStale = dataAgeSec !== null && dataAgeSec > 30;
  const currentMeta = PAGE_META[page];

  const navItems: { id: NavPage; label: string; icon: React.ReactNode; adminOnly?: boolean }[] = [
    { id: 'dashboard', label: '监控总览', icon: <LayoutDashboard className="w-5 h-5" /> },
    { id: 'racks', label: '机柜管理', icon: <Boxes className="w-5 h-5" /> },
    { id: 'devices', label: 'GPU 设备', icon: <Server className="w-5 h-5" /> },
    { id: 'alarms', label: '告警中心', icon: <Bell className="w-5 h-5" /> },
    { id: 'rules', label: '告警规则', icon: <SlidersHorizontal className="w-5 h-5" /> },
    { id: 'pipeline', label: '处理链路', icon: <Activity className="w-5 h-5" /> },
    { id: 'audit', label: '审计日志', icon: <FileText className="w-5 h-5" />, adminOnly: true },
  ];

  return (
    <div className="flex h-screen w-screen overflow-hidden bg-[#eeeeee]">
      {mobileMenuOpen && (
        <div
          className="fixed inset-0 z-30 bg-black/40 lg:hidden"
          onClick={() => setMobileMenuOpen(false)}
          aria-hidden="true"
        />
      )}

      {/* Left Sidenav (248px, ThingsBoard #305680) */}
      <aside
        aria-label="主导航"
        className={`fixed lg:static inset-y-0 left-0 z-40 w-[248px] shrink-0 bg-[#305680] text-white flex flex-col shadow-lg transition-transform duration-200 ${
          mobileMenuOpen ? 'translate-x-0' : '-translate-x-full lg:translate-x-0'
        }`}
      >
        <div className="h-[64px] shrink-0 flex items-center gap-3 px-5 border-b border-white/15 bg-[#2a4c71]">
          <div className="w-9 h-9 rounded bg-white/15 border border-white/20 flex items-center justify-center shrink-0">
            <Cpu className="w-5 h-5 text-white" />
          </div>
          <div className="min-w-0">
            <div className="text-[16px] font-medium tracking-wide leading-tight truncate">ThermoStream</div>
            <div className="text-[11px] text-[#a7c1de] leading-tight mt-0.5 truncate">GPU 监控与告警平台</div>
          </div>
        </div>

        <nav className="flex-1 overflow-y-auto py-3">
          {navItems
            .filter((item) => !item.adminOnly || isAdmin)
            .map((item) => {
              const active = page === item.id;
              return (
                <button
                  key={item.id}
                  onClick={() => {
                    onNavigate(item.id);
                    setMobileMenuOpen(false);
                  }}
                  aria-current={active ? 'page' : undefined}
                  className={`w-full flex items-center gap-3 px-5 py-3 text-left transition-colors relative ${
                    active ? 'bg-white/15 text-white font-medium' : 'text-white/85 hover:bg-white/10 hover:text-white'
                  }`}
                >
                  {active && <span className="absolute left-0 top-1.5 bottom-1.5 w-[3px] bg-[#a7c1de] rounded-r" />}
                  <span className="shrink-0">{item.icon}</span>
                  <span className="flex-1 text-[14px] leading-tight whitespace-nowrap">{item.label}</span>
                  {item.id === 'alarms' && activeAlarmCount > 0 && (
                    <span
                      className={`min-w-[20px] h-5 px-1.5 rounded-full text-[11px] font-medium tabular-nums flex items-center justify-center ${
                        criticalCount > 0 ? 'bg-[rgb(209,39,48)] text-white' : 'bg-[#f66716] text-white'
                      }`}
                    >
                      {activeAlarmCount}
                    </span>
                  )}
                </button>
              );
            })}
        </nav>

        <div className="p-4 border-t border-white/10 text-[12px] text-[#a7c1de] flex items-center justify-between">
          <span>ThermoStream</span>
          <span className="font-mono text-[11px]">Operate</span>
        </div>
      </aside>

      {/* Main Content */}
      <div className="flex-1 flex flex-col min-w-0 overflow-hidden">
        <header className="h-[64px] shrink-0 bg-[#305680] text-white px-4 lg:px-6 flex items-center justify-between shadow-md z-20 gap-3">
          <div className="flex items-center gap-3 min-w-0">
            <button
              onClick={() => setMobileMenuOpen(true)}
              className="lg:hidden p-2 -ml-2 rounded-full hover:bg-white/10 shrink-0"
              aria-label="打开导航菜单"
            >
              <Menu className="w-5 h-5" />
            </button>
            <span className="text-white/90 shrink-0 hidden sm:inline-flex">{currentMeta.icon}</span>
            <div className="min-w-0">
              <h1 className="text-[18px] lg:text-[19px] font-normal leading-tight truncate">{currentMeta.title}</h1>
              <p className="text-[11px] text-[#a7c1de] truncate hidden md:block">{currentMeta.subtitle}</p>
            </div>
          </div>

          <div className="flex items-center gap-2 shrink-0">
            <div
              className={`hidden md:flex items-center gap-2 px-2.5 py-1 rounded text-[12px] border whitespace-nowrap ${
                !wsConnected
                  ? 'bg-red-500/20 border-red-300/40 text-red-100'
                  : isStale
                  ? 'bg-amber-500/20 border-amber-300/40 text-amber-100'
                  : 'bg-white/10 border-white/15 text-white/95'
              }`}
              title="WebSocket 实时通道与最近遥测数据新鲜度"
            >
              <span
                className={`w-2 h-2 rounded-full shrink-0 ${
                  !wsConnected ? 'bg-red-400' : isStale ? 'bg-amber-300' : 'bg-emerald-400'
                }`}
              />
              <span>{wsConnected ? '实时通道正常' : '连接断开 · 重连中'}</span>
              <span className="text-white/50">|</span>
              <span className="font-mono text-[11px]">最近数据：{formatRelative(latestDataAt)}</span>
            </div>

            <button
              onClick={() => onNavigate('alarms')}
              className="relative p-2 rounded-full hover:bg-white/10 transition-colors"
              title="查看活跃告警"
              aria-label="查看活跃告警"
            >
              <Bell className="w-5 h-5" />
              {activeAlarmCount > 0 && (
                <span className="absolute top-1 right-1 min-w-[16px] h-4 px-1 rounded-full bg-[rgb(209,39,48)] text-[10px] font-semibold tabular-nums flex items-center justify-center">
                  {activeAlarmCount}
                </span>
              )}
            </button>

            <div className="flex items-center gap-2 pl-2 ml-1 border-l border-white/15">
              <div className="w-8 h-8 rounded-full bg-[#527dad] flex items-center justify-center border border-white/25 shrink-0">
                <User className="w-4 h-4" />
              </div>
              <div className="hidden sm:block leading-tight">
                <div className="text-[13px] font-medium whitespace-nowrap">{user?.displayName}</div>
                <div className="text-[10px] text-[#a7c1de] whitespace-nowrap">
                  {user ? ROLE_LABELS[user.role] : ''}
                </div>
              </div>
              <button
                onClick={logout}
                className="p-1.5 rounded-full hover:bg-white/15 text-white/85 hover:text-white ml-1 shrink-0"
                title="退出登录"
                aria-label="退出登录"
              >
                <LogOut className="w-4 h-4" />
              </button>
            </div>
          </div>
        </header>

        <main ref={mainRef} className="flex-1 overflow-y-auto tb-scroll p-4 lg:p-5">
          {children}
        </main>
      </div>
    </div>
  );
};
