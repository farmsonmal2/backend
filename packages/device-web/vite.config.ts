import { defineConfig } from 'vite';
import basicSsl from '@vitejs/plugin-basic-ssl';

// 개발 페이지(녹화 도구·점검 화면). 카메라·마이크 권한 때문에 HTTPS로 연다.
export default defineConfig({
  root: 'dev',
  publicDir: '../public',
  plugins: [basicSsl()],
  server: { https: true, host: true, port: 5174, fs: { allow: ['../..', '../../..'] } },
  worker: { format: 'es' },
  optimizeDeps: { exclude: ['@mediapipe/tasks-vision'] },
});
