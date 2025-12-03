/** @type {import('next').NextConfig} */
const nextConfig = {
  reactStrictMode: true,
  // Emits a self-contained server bundle so the runtime image can drop
  // node_modules entirely.
  output: "standalone",
  poweredByHeader: false,
  eslint: {
    dirs: ["app", "components", "lib"],
  },
};

export default nextConfig;
