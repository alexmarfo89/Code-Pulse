import type { Metadata } from "next";

export const metadata: Metadata = {
  title: "Pull request",
};

export default function PrLayout({ children }: { children: React.ReactNode }) {
  return children;
}
