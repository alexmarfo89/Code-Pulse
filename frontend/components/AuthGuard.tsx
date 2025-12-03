"use client";

import { usePathname, useRouter } from "next/navigation";
import { useEffect, useState } from "react";

import { onSessionChange, readSession, type Session } from "@/lib/auth";

/**
 * Client-side gate for the authenticated shell.
 *
 * This is a routing convenience, not a security boundary: the token is checked
 * by the gateway on every request, so a user who defeats this sees an empty
 * page and a stream of 401s.
 */
export function AuthGuard({ children }: { children: (session: Session) => React.ReactNode }) {
  const router = useRouter();
  const pathname = usePathname();
  const [session, setSession] = useState<Session | null>(null);
  const [checked, setChecked] = useState(false);

  useEffect(() => {
    const sync = () => {
      const current = readSession();
      setSession(current);
      setChecked(true);
      if (!current) {
        router.replace(`/login?next=${encodeURIComponent(pathname)}`);
      }
    };

    sync();
    return onSessionChange(sync);
  }, [router, pathname]);

  if (!checked) {
    return (
      <div className="flex min-h-screen items-center justify-center">
        <span className="text-sm text-slate-500">Loading…</span>
      </div>
    );
  }

  if (!session) return null;

  return <>{children(session)}</>;
}
