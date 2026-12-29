import React, { useState } from 'react';
import { AlertCircle, Cpu, Lock, User } from 'lucide-react';
import { useAuth } from '../context/AuthContext';

export const LoginPage: React.FC = () => {
  const { login, sessionExpired, clearSessionExpired } = useAuth();
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setError(null);
    clearSessionExpired();
    setSubmitting(true);
    try {
      await login(username.trim(), password);
    } catch (err) {
      setError(err instanceof Error ? err.message : '登录失败，请检查账号密码或服务连接状态');
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="min-h-screen w-screen bg-[#eeeeee] flex items-center justify-center p-4">
      <div className="w-full max-w-[400px] tb-card overflow-hidden animate-fade-in">
        <div className="bg-[#305680] px-6 py-5 text-white flex items-center gap-3.5">
          <div className="w-10 h-10 rounded bg-white/15 border border-white/25 flex items-center justify-center shrink-0">
            <Cpu className="w-5 h-5" />
          </div>
          <div>
            <h1 className="text-[19px] font-medium tracking-wide leading-tight">ThermoStream</h1>
            <p className="text-[12px] text-[#a7c1de] mt-0.5">智算中心 GPU 服务器监控与告警平台</p>
          </div>
        </div>

        <form onSubmit={handleSubmit} className="p-6 space-y-4">
          {sessionExpired && !error && (
            <div
              role="status"
              className="p-3 rounded bg-amber-50 border border-amber-200 text-amber-800 text-[13px] flex items-center gap-2"
            >
              <AlertCircle className="w-4 h-4 shrink-0" />
              <span>会话已过期，请重新登录</span>
            </div>
          )}

          {error && (
            <div
              role="alert"
              className="p-3 rounded bg-red-50 border border-red-200 text-red-700 text-[13px] flex items-center gap-2"
            >
              <AlertCircle className="w-4 h-4 shrink-0" />
              <span>{error}</span>
            </div>
          )}

          <div>
            <label htmlFor="login-username" className="block text-[12px] font-medium text-slate-700 mb-1.5">
              账号
            </label>
            <div className="relative">
              <User className="w-4 h-4 text-slate-400 absolute left-3 top-1/2 -translate-y-1/2" />
              <input
                id="login-username"
                name="username"
                type="text"
                autoComplete="username"
                value={username}
                onChange={(e) => setUsername(e.target.value)}
                required
                autoFocus
                className="w-full pl-9 pr-3 py-2.5 text-[14px] border border-slate-300 rounded focus:outline-none focus:border-[#305680]"
                placeholder="请输入运维账号"
              />
            </div>
          </div>

          <div>
            <label htmlFor="login-password" className="block text-[12px] font-medium text-slate-700 mb-1.5">
              密码
            </label>
            <div className="relative">
              <Lock className="w-4 h-4 text-slate-400 absolute left-3 top-1/2 -translate-y-1/2" />
              <input
                id="login-password"
                name="password"
                type="password"
                autoComplete="current-password"
                value={password}
                onChange={(e) => setPassword(e.target.value)}
                required
                className="w-full pl-9 pr-3 py-2.5 text-[14px] border border-slate-300 rounded focus:outline-none focus:border-[#305680]"
                placeholder="请输入登录密码"
              />
            </div>
          </div>

          <button
            type="submit"
            disabled={submitting}
            className="w-full py-2.5 rounded bg-[#305680] hover:bg-[#527dad] disabled:opacity-60 text-white text-[14px] font-medium transition-colors shadow-sm"
          >
            {submitting ? '正在验证...' : '登 录'}
          </button>

          <p className="text-[11px] text-slate-500 text-center pt-1">
            请使用管理员分配的运维账号与口令登录系统
          </p>
        </form>
      </div>
    </div>
  );
};
