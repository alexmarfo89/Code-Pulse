import type { Metadata } from "next";

// The page itself is a client component and cannot export metadata, so the
// title lives in a server layout wrapping it.
export const metadata: Metadata = {
  title: "Dashboard",
};

export default function DashboardLayout({ children }: { children: React.ReactNode }) {
  return children;
}
