import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      '/api': {
        target: 'http://localhost:8899',
        changeOrigin: true,
      },
    },
  },
  build: {
    outDir: 'dist',
    emptyOutDir: true,
    chunkSizeWarningLimit: 900,
    rollupOptions: {
      output: {
        manualChunks(id) {
          const normalizedId = id.replace(/\\/g, '/');
          if (normalizedId.includes('commonjsHelpers')) return 'vendor-react';
          if (!normalizedId.includes('/node_modules/')) return;
          if (normalizedId.includes('/@codemirror/') || normalizedId.includes('/@lezer/')) return 'vendor-codemirror';
          if (normalizedId.includes('/@xyflow/')) return 'vendor-xyflow';
          if (normalizedId.includes('/@tanstack/')) return 'vendor-virtual';
          if (normalizedId.includes('/lucide-react/')) return 'vendor-icons';
          if (normalizedId.includes('/axios/')) return 'vendor-http';
          if (normalizedId.includes('/dayjs/')) return 'vendor-dayjs';
          if (
            normalizedId.includes('/react-dom/') ||
            normalizedId.includes('/react-router') ||
            normalizedId.includes('/@remix-run/') ||
            normalizedId.includes('/scheduler/') ||
            normalizedId.includes('/react/')
          ) {
            return 'vendor-react';
          }
          if (
            normalizedId.includes('/antd/') ||
            normalizedId.includes('/@ant-design/') ||
            normalizedId.includes('/rc-') ||
            normalizedId.includes('/@rc-component/')
          ) {
            return 'vendor-antd';
          }
        },
      },
    },
  },
});
