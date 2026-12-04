import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
export default defineConfig({
  plugins: [react()],
  resolve: { dedupe: ['react', 'react-dom', 'react-router', 'react-router-dom'] },
  server: { proxy: {
    '/api': 'http://127.0.0.1:8080',
    '/images': 'http://127.0.0.1:8080',
    '/ws': { target: 'ws://127.0.0.1:8080', ws: true },
  } },
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/test/setup.js'],
  },
});
