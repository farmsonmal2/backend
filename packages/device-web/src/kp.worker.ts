/// <reference lib="webworker" />
// MediaPipe를 UI 스레드 밖에서 돌린다 (웹 detectForVideo는 동기라 메인에서 돌리면 화면이 끊김).
import { FilesetResolver } from '@mediapipe/tasks-vision';
import { Detector, type DetectorOptions, type DetectRequest } from './detector';

export type WorkerIn =
  | { type: 'init'; options: DetectorOptions }
  | ({ type: 'detect'; id: number } & Omit<DetectRequest, 'image'> & { image: ImageBitmap });

let det: Detector | null = null;

/**
 * tasks-vision은 Worker에서 wasm 로더를 importScripts로 불러오는데, module worker에서는
 * importScripts가 TypeError를 던진다. 로더를 먼저 fetch해서 전역 스코프에 실행(간접 eval)해
 * ModuleFactory를 만들어 두고, importScripts는 아무 일도 안 하게 바꾼다.
 */
async function preloadWasmLoader(assetBase: string) {
  const fs = await FilesetResolver.forVisionTasks(`${assetBase}/wasm`);
  const code = await (await fetch(fs.wasmLoaderPath)).text();
  (0, eval)(code);
  (self as unknown as { importScripts: (...u: string[]) => void }).importScripts = () => {};
}

self.onmessage = async (e: MessageEvent<WorkerIn>) => {
  const m = e.data;
  if (m.type === 'init') {
    try {
      await preloadWasmLoader(m.options.assetBase);
      det = await Detector.create(m.options);
      self.postMessage({ type: 'ready', delegate: det.delegate });
    } catch (err) {
      self.postMessage({ type: 'error', message: String(err) });
    }
    return;
  }
  if (m.type === 'detect') {
    try {
      const r = det!.detect(m);
      self.postMessage({ type: 'result', id: m.id, result: r });
    } catch (err) {
      self.postMessage({ type: 'result', id: m.id, error: String(err) });
    } finally {
      m.image.close();
    }
  }
};
