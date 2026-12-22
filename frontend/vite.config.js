import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import tailwindcss from '@tailwindcss/vite'
import path from 'path'

export default defineConfig({
  plugins: [tailwindcss(), vue()],
  resolve: {
    alias: {
      "@": path.resolve(__dirname, "./src"),
    },
  },
  build: {
    rollupOptions: {
      output: {
        // Vite 8 (Rolldown) takes manualChunks only as a function: pdfjs on its own (loaded lazily by
        // the preview), the framework and data libraries together as vendor
        manualChunks(id) {
          if (!id.includes('node_modules')) return undefined
          if (id.includes('/pdfjs-dist/')) return 'pdfjs'
          if (/\/node_modules\/(vue|@vue|pinia|@tanstack\/vue-(query|table|virtual)|@tanstack\/(query|table|virtual)-core)\//.test(id)) return 'vendor'
          return undefined
        },
      },
    },
  },
  server: {
    proxy: {
      '/api': {
        // Keeping default URL as requested
        target: process.env.VITE_API_URL || 'http://127.0.0.1:9090', 
        changeOrigin: true,
        // Increase timeout for long-running backend jobs
        timeout: 120000,
        proxyTimeout: 120000,
        
        // TRANSPARENT ERROR HANDLING
        // Instead of crashing with 500, return 503 so the Client knows the Backend is down.
        configure: (proxy, _options) => {
          proxy.on('error', (err, _req, res) => {
            console.log('[Proxy] Connection Error:', err.code);
            
            // Prevent double-response if headers already sent
            if (res.headersSent) return;

            // Map connection refusal to 503 Service Unavailable
            if (err.code === 'ECONNREFUSED' || err.code === 'ECONNRESET') {
                res.writeHead(503, {
                  'Content-Type': 'application/json',
                  'X-Proxy-Error': 'Backend-Unreachable'
                });
                res.end(JSON.stringify({ 
                    error: 'Service Unavailable', 
                    message: 'The backend service is currently unreachable.' 
                }));
            } else {
                // Generic fallback
                res.writeHead(500, { 'Content-Type': 'application/json' });
                res.end(JSON.stringify({ error: 'Proxy Error', details: err.message }));
            }
          });
        }
      }
    }
  }
})