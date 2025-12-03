import type { Metadata, Viewport } from "next";

import "./globals.css";

export const metadata: Metadata = {
  title: {
    default: "CodePulse",
    template: "%s · CodePulse",
  },
  description: "ML-powered code review intelligence: bug risk, coverage deltas and static findings per pull request.",
};

export const viewport: Viewport = {
  themeColor: "#07090f",
};

export default function RootLayout({ children }: { children: React.ReactNode }) {
  return (
    // suppressHydrationWarning: the auth shell swaps content once the token is
    // read from localStorage, which the server cannot know about.
    <html lang="en" suppressHydrationWarning>
      <body className="min-h-screen bg-ink-950">{children}</body>
    </html>
  );
}
