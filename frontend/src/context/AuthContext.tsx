import React, { createContext, useCallback, useContext, useEffect, useRef, useState } from 'react';
import { api, ApiError, ensureCsrfToken, onUnauthorized, setCsrfToken } from '../api/client';
import { streamWs } from '../api/ws';
import { AuthUser } from '../types/index';

interface AuthContextValue {
  user: AuthUser | null;
  loading: boolean;
  sessionExpired: boolean;
  logoutError: string | null;
  isAdmin: boolean;
  canOperate: boolean;
  login: (username: string, password: string) => Promise<void>;
  logout: () => Promise<void>;
  clearSessionExpired: () => void;
  clearLogoutError: () => void;
}

const AuthContext = createContext<AuthContextValue | null>(null);

export const AuthProvider: React.FC<{ children: React.ReactNode }> = ({ children }) => {
  const [user, setUser] = useState<AuthUser | null>(null);
  const [loading, setLoading] = useState(true);
  const [sessionExpired, setSessionExpired] = useState(false);
  const [logoutError, setLogoutError] = useState<string | null>(null);
  const userRef = useRef<AuthUser | null>(null);
  const loggingOutRef = useRef(false);
  userRef.current = user;

  const handleExpiredSession = useCallback(() => {
    streamWs.stop();
    setCsrfToken(null);
    if (userRef.current !== null && !loggingOutRef.current) {
      setSessionExpired(true);
    }
    setUser(null);
  }, []);

  const loadMe = useCallback(async (signal?: AbortSignal) => {
    try {
      await ensureCsrfToken(signal);
      const me = await api.get<AuthUser>('/api/v1/auth/me', { signal });
      if (signal?.aborted) return;
      setUser(me);
      setSessionExpired(false);
      setLogoutError(null);
      streamWs.start();
    } catch {
      if (signal?.aborted) return;
      setUser(null);
      streamWs.stop();
    } finally {
      if (!signal?.aborted) {
        setLoading(false);
      }
    }
  }, []);

  useEffect(() => {
    const ctrl = new AbortController();
    const unsubUnauth = onUnauthorized(handleExpiredSession);
    const unsubWsAuth = streamWs.onAuthError(handleExpiredSession);
    loadMe(ctrl.signal);
    return () => {
      ctrl.abort();
      unsubUnauth();
      unsubWsAuth();
      streamWs.stop();
    };
  }, [loadMe, handleExpiredSession]);

  const login = async (username: string, password: string) => {
    await ensureCsrfToken();
    const res = await api.post<{ user: AuthUser; csrfToken: string }>('/api/v1/auth/login', {
      username,
      password,
    });
    if (res.csrfToken) setCsrfToken(res.csrfToken);
    setSessionExpired(false);
    setLogoutError(null);
    setUser(res.user);
    streamWs.start();
  };

  const logout = async () => {
    loggingOutRef.current = true;
    setLogoutError(null);
    try {
      await api.post('/api/v1/auth/logout');
      streamWs.stop();
      setCsrfToken(null);
      setSessionExpired(false);
      setUser(null);
    } catch (err) {
      if (err instanceof ApiError && err.status === 401) {
        streamWs.stop();
        setCsrfToken(null);
        setSessionExpired(false);
        setUser(null);
        return;
      }
      const message = err instanceof Error ? err.message : '退出登录失败，请稍后重试';
      setLogoutError(message);
      throw err;
    } finally {
      loggingOutRef.current = false;
    }
  };

  const clearSessionExpired = useCallback(() => {
    setSessionExpired(false);
  }, []);

  const clearLogoutError = useCallback(() => {
    setLogoutError(null);
  }, []);

  return (
    <AuthContext.Provider
      value={{
        user,
        loading,
        sessionExpired,
        logoutError,
        isAdmin: user?.role === 'ADMIN',
        canOperate: user?.role === 'ADMIN' || user?.role === 'OPERATOR',
        login,
        logout,
        clearSessionExpired,
        clearLogoutError,
      }}
    >
      {children}
    </AuthContext.Provider>
  );
};

export function useAuth(): AuthContextValue {
  const ctx = useContext(AuthContext);
  if (!ctx) throw new Error('useAuth must be used inside AuthProvider');
  return ctx;
}
