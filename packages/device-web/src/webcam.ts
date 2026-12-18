import { Detector, type DetectorOptions, type DetectResult } from './detector';
import { createExprTracker } from './expr';
import { LEN, type KeypointSource, type KpFrame } from './types';

export interface WebcamSourceOptions extends Partial<DetectorOptions> {
  /** 'auto': Worker 먼저 시도, 실패하면 메인 스레드 */
  thread?: 'auto' | 'worker' | 'main';
  fpsActive?: number; // hello.config.kpFpsActive (기본 30)
  fpsIdle?: number; // hello.config.kpFpsIdle (기본 2)
  /** Worker로 넘기기 전 줄일 가로 px (기본 640). MediaPipe는 안에서 ~256px로 줄이므로 정확도 차이 없음.
   *  좌표는 0~1 비율이라 그대로, frameW/H는 원본 크기로 보냄. 0이면 원본 그대로. */
  detectWidth?: number;
  /** 표정 값 expr 계산 (기본 true, contracts/expr-mood.md) */
  expr?: boolean;
  /** dev 페이지용 통계 */
  onStats?: (s: WebcamStats) => void;
}

export interface WebcamStats {
  thread: 'worker' | 'main';
  delegate: 'GPU' | 'CPU';
  /** 모델별 최근 평균 ms (손 보일 때 기준) */
  msHand: number;
  msPose: number;
  msFace: number;
  emitFps: number;
  detectMs: number; // 최근 평균
  latencyMs: number; // 웹캠 프레임 → onFrame 평균
  /** 1 = 손 있을 때 매 프레임 hand+pose+face, 2 = 느려서 hand + (pose/face 번갈아) */
  faceStride: 1 | 2;
  dropped: number; // 이전 추론이 안 끝나 건너뛴 웹캠 프레임
}

type Backend = {
  thread: 'worker' | 'main';
  delegate: 'GPU' | 'CPU';
  run(video: HTMLVideoElement, ts: number, forceFull: boolean, skipFace: boolean, skipPose: boolean): Promise<DetectResult>;
  close(): void;
};

async function workerBackend(opts: DetectorOptions, detectWidth: number): Promise<Backend> {
  const w = new Worker(new URL('./kp.worker.ts', import.meta.url), { type: 'module' });
  let delegate: 'GPU' | 'CPU' = 'CPU';
  await new Promise<void>((resolve, reject) => {
    const t = setTimeout(() => reject(new Error('worker init timeout')), 20000);
    w.onmessage = (e) => {
      if (e.data.type === 'ready') { delegate = e.data.delegate; clearTimeout(t); resolve(); }
      if (e.data.type === 'error') { clearTimeout(t); reject(new Error(e.data.message)); }
    };
    w.onerror = (e) => { clearTimeout(t); reject(new Error(e.message)); };
    w.postMessage({ type: 'init', options: opts });
  }).catch((e) => { w.terminate(); throw e; });

  let seq = 0;
  let postChain: Promise<unknown> = Promise.resolve(); // 파이프라인 중에도 ts 순서대로 보내기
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
    delegate,
    run(video, ts, forceFull, skipFace, skipPose) {
      const vw = video.videoWidth, vh = video.videoHeight;
      const bitmap = detectWidth > 0 && vw > detectWidth
        ? createImageBitmap(video, { resizeWidth: detectWidth, resizeHeight: Math.round((detectWidth * vh) / vw), resizeQuality: 'medium' })
        : createImageBitmap(video);
      const id = ++seq;
      const result = new Promise<DetectResult>((resolve) => pending.set(id, resolve));
      // 비트맵 생성은 비동기라 순서가 바뀔 수 있음 → 앞 요청을 보낸 뒤에 보냄
      postChain = postChain.then(() => bitmap).then(
        (image) => w.postMessage({ type: 'detect', id, image, ts, forceFull, skipFace, skipPose }, [image]),
        (e) => {
          console.warn('[device-web] createImageBitmap 실패', e);
          const cb = pending.get(id); pending.delete(id);
          cb?.({ ranPose: false, ranFace: false, ms: 0 }); // 멈추지 않게 빈 결과로 끝냄
        },
      );
      return result;
    },
    close: () => w.terminate(),
  };
}

async function mainBackend(opts: DetectorOptions): Promise<Backend> {
  const det = await Detector.create(opts);
  return {
    thread: 'main',
    delegate: det.delegate,
    run: async (video, ts, forceFull, skipFace, skipPose) => det.detect({ image: video, ts, forceFull, skipFace, skipPose }),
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
          backend = await workerBackend(detOpts, options.detectWidth ?? 640);
        } catch (e) {
          if (mode === 'worker') throw e;
          console.warn('[device-web] Worker 초기화 실패, 메인 스레드로 실행', e);
          backend = await mainBackend(detOpts);
        }
      }
      running = true;
      const exprTracker = options.expr === false ? null : createExprTracker();

      let frameId = 0;
      // Worker는 처리 중에 다음 프레임을 미리 받아 둠(최대 2개) → 처리량이 detect 시간에 맞춰짐
      const maxInflight = backend.thread === 'worker' ? 2 : 1;
      let inflight = 0;
      let lastRun = -Infinity;
      let lastEmit = -Infinity;
      let lastPose: number[] | undefined;
      let lastFace: number[] | undefined;
      let faceStride: 1 | 2 = 1;
      let tick = 0;
      let detectEma = 0;
      const mEma = { hand: 0, pose: 0, face: 0 };
      const ema = (k: keyof typeof mEma, v?: number) => { if (v != null) mEma[k] = mEma[k] ? mEma[k] * 0.9 + v * 0.1 : v; };
      let latEma = 0;
      let dropped = 0;
      let emitCount = 0;
      let statsAt = performance.now();
      let lastTs = 0;

      const onVideoFrame = async () => {
        if (!running) return;
        rvfcHandle = video.requestVideoFrameCallback(onVideoFrame);
        const now = performance.now();
        if (inflight >= maxInflight) { dropped++; return; }
        if (now - lastRun < activeGap) return;
        lastRun = now;
        inflight++;
        const captureTs = epochNow();
        const idleDue = now - lastEmit >= idleGap;
        // 느릴 때(faceStride 2): 짝수 프레임은 pose만, 홀수 프레임은 face만 (손은 매 프레임)
        const phase = tick++ % 2;
        const skipFace = faceStride === 2 && phase === 0;
        const skipPose = faceStride === 2 && phase === 1;
        const ts = Math.max(now, lastTs + 1); // detectForVideo는 단조 증가 필요
        lastTs = ts;
        try {
          const r = await backend!.run(video, ts, idleDue, skipFace, skipPose);
          if (!running) return;
          detectEma = detectEma ? detectEma * 0.9 + r.ms * 0.1 : r.ms;
          if (r.lh || r.rh) { ema('hand', r.msHand); ema('pose', r.msPose); ema('face', r.msFace); }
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
          const lat = epochNow() - captureTs; // 명세서 6.2: 웹캠 프레임 → onFrame 호출까지 (onFrame 처리 시간 제외)
          latEma = latEma ? latEma * 0.9 + lat * 0.1 : lat;
          onFrame(f);
        } finally {
          inflight--;
          const t = performance.now();
          if (options.onStats && t - statsAt >= 1000) {
            options.onStats({
              thread: backend?.thread ?? 'main',
              delegate: backend?.delegate ?? 'CPU',
              msHand: mEma.hand,
              msPose: mEma.pose,
              msFace: mEma.face,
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
