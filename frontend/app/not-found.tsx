import Link from "next/link";

export default function NotFound() {
  return (
    <div className="flex min-h-screen items-center justify-center px-4">
      <div className="panel max-w-md px-6 py-8 text-center">
        <p className="font-mono text-xs text-slate-600">404</p>
        <h1 className="mt-1 text-base font-semibold text-white">Page not found</h1>
        <p className="mt-2 text-sm text-slate-400">That route does not exist in CodePulse.</p>
        <Link href="/dashboard" className="btn-primary mt-5">
          Back to dashboard
        </Link>
      </div>
    </div>
  );
}
