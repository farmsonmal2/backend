import type { KpFrame, KpRecording, KpSegment, Mood } from './types';

export interface RecordingMeta {
  kind: 'word' | 'sentence';
  glosses: string[];
  signer: string; // P01 ... (이름 금지)
  consent: boolean;
  /** 문장 유형 정답 (mood 데이터 녹화 때) */
  mood?: Mood;
}

const pad = (n: number) => String(n).padStart(2, '0');

function isoLocal(d = new Date()): string {
  const off = -d.getTimezoneOffset();
  const sign = off >= 0 ? '+' : '-';
  const a = Math.abs(off);
  return (
    `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T` +
    `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}` +
    `${sign}${pad(Math.floor(a / 60))}:${pad(a % 60)}`
  );
}

/** kind: word 녹화의 구간 자동 제안: 손이 처음~마지막으로 보인 프레임 ±100ms. 사람이 확인만 한다. */
export function autoWordSegment(gloss: string, frames: KpFrame[], marginMs = 100): KpSegment | null {
  if (!frames.length) return null;
  const t0 = frames[0].captureTs;
  const end = frames[frames.length - 1].captureTs - t0;
  const vis = frames.filter((f) => f.handsVisible);
  if (!vis.length) return null;
  return {
    gloss,
    startMs: Math.max(0, vis[0].captureTs - t0 - marginMs),
    endMs: Math.min(end, vis[vis.length - 1].captureTs - t0 + marginMs),
  };
}

/** 파일 이름. sentence는 gloss 전체 + mood(평서 제외)를 넣어, 첫 단어가 같은 문장끼리 이름이 겹치지 않게 한다. */
export function recordingFileName(
  rec: Pick<KpRecording, 'glosses' | 'signer'> & Partial<Pick<KpRecording, 'kind' | 'mood'>>,
  take: number,
  scenario?: string,
) {
  const base = scenario
    ?? (rec.kind === 'sentence'
      ? rec.glosses.join('-') + (rec.mood && rec.mood !== 'statement' ? `-${rec.mood}` : '')
      : rec.glosses[0]);
  return `${base}__${rec.signer}__${pad(take)}.kp.json`;
}

/** 프레임을 모아 .kp.json 객체를 만든다. 원본 영상은 받지도 저장하지도 않는다. */
export function createRecorder(meta: RecordingMeta) {
  if (!/^P\d{2,}$/.test(meta.signer)) throw new Error('signer는 P01 형식의 코드만 (이름 금지)');
  const frames: KpFrame[] = [];
  const recordedAt = isoLocal();
  return {
    push(f: KpFrame) {
      frames.push(f);
    },
    get frameCount() {
      return frames.length;
    },
    finish(segments?: KpSegment[]): KpRecording {
      // 손이 보이는 연속 프레임 간격의 중앙값으로 fps 계산 (유휴 2fps 프레임 제외)
      const gaps: number[] = [];
      for (let i = 1; i < frames.length; i++)
        if (frames[i].handsVisible && frames[i - 1].handsVisible) gaps.push(frames[i].captureTs - frames[i - 1].captureTs);
      gaps.sort((a, b) => a - b);
      const med = gaps.length ? gaps[gaps.length >> 1] : 0;
      let segs = segments;
      if (!segs) {
        if (meta.kind === 'word') {
          const s = autoWordSegment(meta.glosses[0], frames);
          segs = s ? [s] : [];
        } else segs = [];
      }
      return {
        format: 'sonmal-kp',
        version: 1,
        kind: meta.kind,
        glosses: meta.glosses,
        signer: meta.signer,
        consent: meta.consent,
        recordedAt,
        fps: med > 0 ? Math.round(1000 / med) : 30,
        ...(meta.mood ? { mood: meta.mood } : {}),
        segments: segs,
        frames: frames.map((f, i) => ({ ...f, frameId: i })),
      };
    },
  };
}
