import type { KeypointSource, KpFrame, KpRecording } from './types';

export interface ReplayOptions {
  loop?: boolean;
  onEnd?: () => void;
}

/**
 * 녹화 파일을 원래 captureTs 간격대로 다시 내보낸다. captureTs는 재생 시점 기준으로 다시 찍고
 * frameId는 0부터 새로 매기므로, 서버는 실제 웹캠과 구분하지 못한다 (명세서 6.3, 시연 예비용).
 */
export function createReplaySource(recording: KpRecording, opts: ReplayOptions = {}): KeypointSource {
  let timer: ReturnType<typeof setTimeout> | null = null;
  let running = false;
  return {
    async start(onFrame) {
      const src = recording.frames;
      if (!src.length) return;
      running = true;
      let frameId = 0;
      const play = () => {
        const t0 = src[0].captureTs;
        const wall0 = Date.now();
        let i = 0;
        const step = () => {
          if (!running) return;
          // 밀리지 않게 벽시계 기준으로 맞춤
          while (i < src.length && src[i].captureTs - t0 <= Date.now() - wall0) {
            const { frameId: _f, captureTs, ...rest } = src[i];
            const f: KpFrame = { ...rest, frameId: frameId++, captureTs: wall0 + (captureTs - t0) };
            onFrame(f);
            i++;
          }
          if (i < src.length) {
            timer = setTimeout(step, Math.max(0, src[i].captureTs - t0 - (Date.now() - wall0)));
          } else if (opts.loop) {
            timer = setTimeout(play, 500);
          } else {
            running = false;
            opts.onEnd?.();
          }
        };
        step();
      };
      play();
    },
    stop() {
      running = false;
      if (timer) clearTimeout(timer);
    },
  };
}
