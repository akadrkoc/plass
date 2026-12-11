import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from 'react'
import { ApiError, setUnauthorizedHandler, tokenStore } from '../api/client'
import { api } from '../api/endpoints'
import type { AuthResponse, User } from '../api/types'

interface AuthContextValue {
  user: User | null
  /** True until we know whether a stored token is still valid. */
  restoring: boolean
  /** Set when a stored token could not be checked (network or server error); the token is kept. */
  restoreFailed: boolean
  retryRestore: () => void
  /** True after the server rejected our token, until the next login or logout. */
  sessionExpired: boolean
  login: (email: string, password: string) => Promise<User>
  register: (fullName: string, email: string, password: string) => Promise<User>
  logout: () => void
}

const AuthContext = createContext<AuthContextValue | null>(null)

export function AuthProvider({ children }: { children: ReactNode }) {
  const [user, setUser] = useState<User | null>(null)
  const [restoring, setRestoring] = useState(() => tokenStore.get() !== null)

  const [restoreFailed, setRestoreFailed] = useState(false)
  const [sessionExpired, setSessionExpired] = useState(false)

  const logout = useCallback(() => {
    tokenStore.clear()
    setUser(null)
    setSessionExpired(false)
    setRestoreFailed(false)
  }, [])

  const checkToken = useCallback(() => {
    const sent = tokenStore.get()
    // Ignore a result for a token that has since been replaced (login, logout, another 401).
    const current = () => tokenStore.get() === sent
    api.auth
      .me()
      .then((me) => {
        if (current()) setUser(me)
      })
      .catch((error: unknown) => {
        if (!current()) return
        // Keep the token only for transient failures (network, 429, 5xx) so a blip does not log the user out.
        // Any other answer (401 already handled, 404 for a deleted user, 403...) means the token is useless.
        if (error instanceof ApiError && error.status !== 0 && error.status !== 429 && error.status < 500) {
          if (error.status !== 401) {
            tokenStore.clear()
            setSessionExpired(true)
          }
        } else {
          setRestoreFailed(true)
        }
      })
      .finally(() => setRestoring(false))
  }, [])

  const retryRestore = useCallback(() => {
    setRestoring(true)
    setRestoreFailed(false)
    checkToken()
  }, [checkToken])

  useEffect(() => {
    // The server rejected our token (expired or invalid): log out and say why on the login page.
    setUnauthorizedHandler((rejected) => {
      if (tokenStore.get() !== rejected) return // a newer login already replaced it
      tokenStore.clear()
      setUser(null)
      setSessionExpired(true)
    })
    if (tokenStore.get()) checkToken()
  }, [checkToken])

  const accept = useCallback((response: AuthResponse) => {
    tokenStore.set(response.token)
    setUser(response.user)
    setSessionExpired(false)
    setRestoreFailed(false)
    return response.user
  }, [])

  const value = useMemo<AuthContextValue>(
    () => ({
      user,
      restoring,
      restoreFailed,
      retryRestore,
      sessionExpired,
      logout,
      login: (email, password) => api.auth.login(email, password).then(accept),
      register: (fullName, email, password) => api.auth.register(fullName, email, password).then(accept),
    }),
    [user, restoring, restoreFailed, retryRestore, sessionExpired, logout, accept],
  )

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>
}

export function useAuth() {
  const context = useContext(AuthContext)
  if (!context) throw new Error('useAuth must be used inside <AuthProvider>')
  return context
}
