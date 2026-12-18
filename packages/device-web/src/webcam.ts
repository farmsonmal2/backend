import { Detector, type DetectorOptions, type DetectResult } from './detector';
import { createExprTracker } from './expr';
import { LEN, type KeypointSource, type KpFrame } from './types';

export interface WebcamSourceOptions extends Partial<DetectorOptions> {
  /** 'auto': Worker 먼저 시도, 실패하면 메인 스레드 */
  thread?: 'auto' | 'worker' | 'main';
  fpsActive?: number; // hello.config.kpFpsActive (기본 30)
  fpsIdle?: number; // hello.config.kpFpsIdle (기본 2)
  /** 표정 값 expr 계산 (기본 true, contracts/expr-mood.md) */
  expr?: boolean;
  /** dev 페이지용 통계 */
  onStats?: (s: WebcamStats) => void;
}

export interface WebcamStats {
  thread: 'worker' | 'main';
  emitFps: number;
  detectMs: number; // 최근 평균
  latencyMs: number; // 웹캠 프레임 → onFrame 평균
  faceStride: 1 | 2;
  dropped: number; // 이전 추론이 안 끝나 건너뛴 웹캠 프레임
}

type Backend = {
  thread: 'worker' | 'main';
  run(video: HTMLVideoElement, ts: number, forceFull: boolean, skipFace: boolean): Promise<DetectResult>;
  close(): void;
};

async function workerBackend(opts: DetectorOptions): Promise<Backend> {
  const w = new Worker(new URL('./kp.worker.ts', import.meta.url), { type: 'module' });
  await new Promise<void>((resolve, reject) => {
    const t = setTimeout(() => reject(new Error('worker init timeout')), 20000);
    w.onmessage = (e) => {
      if (e.data.type === 'ready') { clearTimeout(t); resolve(); }
      if (e.data.type === 'error') { clearTimeout(t); reject(new Error(e.data.message)); }
    };
    w.onerror = (e) => { clearTimeout(t); reject(new Error(e.message)); };
    w.postMessage({ type: 'init', options: opts });
  }).catch((e) => { w.terminate(); throw e; });

  let seq = 0;
  const pending = new Map<number, (r: DetectResult) => void>();
  w.onmessage = (e) => {
    if (e.data.type !== 'result') return;
    const cb = pending.get(e.data.id);
    pending.delete(e.data.id);
    if (e.data.error) console.warn('[device-web] detect 실패', e.data.error);
    cb?.(e.data.result ?? { ranPose: false, ranFace: false, ms: 0 });
  };
  return {
    thread: 'worker',
    async run(video, ts, forceFull, skipFace) {
      const image = await createImageBitmap(video);
      const id = ++seq;
      return new Promise((resolve) => {
        pending.set(id, resolve);
        w.postMessage({ type: 'detect', id, image, ts, forceFull, skipFace }, [image]);
      });
    },
    close: () => w.terminate(),
  };
}

async function mainBackend(opts: DetectorOptions): Promise<Backend> {
  const det = await Detector.create(opts);
  return {
    thread: 'main',
    run: async (video, ts, forceFull, skipFace) => det.detect({ image: video, ts, forceFull, skipFace }),
    close: () => det.close(),
  };
}

const ZERO_POSE = new Array(LEN.pose).fill(0);
const epochNow = () => Math.round(performance.timeOrigin + performance.now());

/**
 * 웹캠 → KpFrame. 손 감지는 웹캠 프레임마다(최대 fpsActive) 계속 돌리고,
 * 손이 없을 때는 Pose·Face 실행과 onFrame 전송만 fpsIdle로 줄인다
 * (손 감지까지 2fps로 내리면 수어 시작 후 최대 500ms를 놓치므로).
 */
export function createWebcamSource(video: HTMLVideoElement, options: WebcamSourceOptions = {}): KeypointSource {
  const detOpts: DetectorOptions = {
    assetBase: options.assetBase ?? '/mediapipe',
    delegate: options.delegate,
    poseModel: options.poseModel,
    swapHandedness: options.swapHandedness,
  };
  const activeGap = 1000 / (options.fpsActive ?? 30) - 3; // 30fps 카메라의 지터 허용
  const idleGap = 1000 / (options.fpsIdle ?? 2);

  let backend: Backend | null = null;
  let ownStream: MediaStream | null = null;
  let running = false;
  let rvfcHandle = 0;

  return {
    async start(onFrame) {
      if (running) return;
      if (!video.srcObject) {
        ownStream = await navigator.mediaDevices.getUserMedia({
          // 명세서 v1.1 6.1: 시연 웹캠 1280×720 고정, 녹화도 같은 설정
          video: { width: { ideal: 1280 }, height: { ideal: 720 }, frameRate: { ideal: 30 } },
          audio: false,
        });
        video.srcObject = ownStream;
      }
      video.muted = true;
      video.playsInline = true;
      await video.play();

      const mode = options.thread ?? 'auto';
      if (mode === 'main') backend = await mainBackend(detOpts);
      else {
        try {
          backend = await workerBackend(detOpts);
        } catch (e) {
          if (mode === 'worker') throw e;
          console.warn('[device-web] Worker 초기화 실패, 메인 스레드로 실행', e);
          backend = await mainBackend(detOpts);
        }
      }
      running = true;
      const exprTracker = options.expr === false ? null : createExprTracker();

      let frameId = 0;
      let busy = false;
      let lastRun = -Infinity;
      let lastEmit = -Infinity;
      let lastPose: number[] | undefined;
      let lastFace: number[] | undefined;
      let faceStride: 1 | 2 = 1;
      let tick = 0;
      let detectEma = 0;
      let latEma = 0;
      let dropped = 0;
      let emitCount = 0;
      let statsAt = performance.now();
      let lastTs = 0;

      const onVideoFrame = async () => {
        if (!running) return;
        rvfcHandle = video.requestVideoFrameCallback(onVideoFrame);
        const now = performance.now();
        if (busy) { dropped++; return; }
        if (now - lastRun < activeGap) return;
        lastRun = now;
        busy = true;
        const captureTs = epochNow();
        const idleDue = now - lastEmit >= idleGap;
        const skipFace = faceStride === 2 && tick++ % 2 === 1;
        const ts = Math.max(now, lastTs + 1); // detectForVideo는 단조 증가 필요
        lastTs = ts;
        try {
          const r = await backend!.run(video, ts, idleDue, skipFace);
          if (!running) return;
          detectEma = detectEma ? detectEma * 0.9 + r.ms * 0.1 : r.ms;
          // 지연 목표 33ms(30fps). 넘으면 Face를 2프레임에 1번.
          if (detectEma > 30) faceStride = 2;
          else if (detectEma < 20) faceStride = 1;

          const handsVisible = !!(r.lh || r.rh);
          if (!handsVisible && !idleDue) return;
          if (r.ranPose) lastPose = r.pose ?? lastPose;
          if (r.ranFace) lastFace = r.face;
          const f: KpFrame = {
            frameId: frameId++,
            captureTs,
            frameW: video.videoWidth,
            frameH: video.videoHeight,
            handsVisible,
            pose: (r.ranPose ? r.pose : undefined) ?? lastPose ?? ZERO_POSE,
          };
          if (r.lh) f.lh = r.lh;
          if (r.rh) f.rh = r.rh;
          const face = r.ranFace ? r.face : lastFace; // 건너뛴 프레임은 직전 값
          if (face) f.face = face;
          const expr = exprTracker?.update(f);
          if (expr) f.expr = expr;
          lastEmit = now;
          emitCount++;
          onFrame(f);
          latEma = latEma ? latEma * 0.9 + (epochNow() - captureTs) * 0.1 : epochNow() - captureTs;
        } finally {
          busy = false;
          const t = performance.now();
          if (options.onStats && t - statsAt >= 1000) {
            options.onStats({
              thread: backend?.thread ?? 'main',
              emitFps: (emitCount * 1000) / (t - statsAt),
              detectMs: detectEma,
              latencyMs: latEma,
              faceStride,
              dropped,
            });
            emitCount = 0;
            statsAt = t;
          }
        }
      };
      rvfcHandle = video.requestVideoFrameCallback(onVideoFrame);
    },

    stop() {
      running = false;
      video.cancelVideoFrameCallback?.(rvfcHandle);
      backend?.close();
      backend = null;
      if (ownStream) {
        ownStream.getTracks().forEach((t) => t.stop());
        if (video.srcObject === ownStream) video.srcObject = null;
        ownStream = null;
      }
    },
  };
}
