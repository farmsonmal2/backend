// 표정 값 expr 계산. 정의는 contracts/expr-mood.md 1장, 기준 구현은 ml/sign-word/sonmal_kp/expr.py.
// 두 구현이 같은 값을 내야 한다 (ml/sign-word/expr_parity.py로 대조).
import type { KpExpr, KpFrame } from './types';

export const EXPR_KEYS = ['browUp', 'browDown', 'eyeWide', 'headYaw', 'headPitch'] as const;
type Raw = Record<(typeof EXPR_KEYS)[number], number>;

const BASELINE_WINDOW = 10; // 손 내린 프레임 최근 10개
const BASELINE_MIN = 4; // 4개 미만이면 기준선 없음 → expr 안 보냄

/** 소수 3자리, .5는 올림 (Python 쪽과 같은 규칙), -0 → 0 */
const r3 = (v: number) => Math.floor(v * 1000 + 0.5) / 1000 + 0;

/** face40(120개) → 기준선 빼기 전 값. 픽셀 좌표(x·W, y·H)로 계산. 눈 사이 거리가 0이면 null. */
export function exprRaw(face: number[], W: number, H: number): Raw | null {
  const X = (i: number) => face[i * 3] * W;
  const Y = (i: number) => face[i * 3 + 1] * H;
  const mean = (idx: number[], f: (i: number) => number) => idx.reduce((s, i) => s + f(i), 0) / idx.length;
  const dist = (a: number, b: number) => Math.hypot(X(a) - X(b), Y(a) - Y(b));
  const range = (a: number, b: number) => Array.from({ length: b - a + 1 }, (_, k) => a + k);

  const eL = range(10, 15), eR = range(16, 21), bL = range(0, 4), bR = range(5, 9);
  const eLx = mean(eL, X), eLy = mean(eL, Y), eRx = mean(eR, X), eRy = mean(eR, Y);
  const iod = Math.hypot(eLx - eRx, eLy - eRy);
  if (iod < 1e-6) return null;
  const midX = (eLx + eRx) / 2, midY = (eLy + eRy) / 2;
  const wL = dist(10, 13), wR = dist(16, 19);
  if (wL < 1e-6 || wR < 1e-6) return null;
  return {
    browUp: ((eLy - mean(bL, Y)) + (eRy - mean(bR, Y))) / 2 / iod,
    browDown: -dist(4, 9) / iod,
    eyeWide: (dist(11, 15) / wL + dist(12, 14) / wL + dist(17, 21) / wR + dist(18, 20) / wR) / 4,
    headYaw: (X(38) - midX) / iod,
    headPitch: (Y(38) - midY) / iod,
  };
}

function median(a: number[]): number {
  const s = [...a].sort((x, y) => x - y);
  const m = s.length >> 1;
  return s.length % 2 ? s[m] : (s[m - 1] + s[m]) / 2;
}

/**
 * 프레임 순서대로 넣으면 expr를 돌려준다 (없으면 undefined).
 * 1) 손이 안 보이고 얼굴이 있으면 raw를 기준선 창에 넣는다 (먼저 갱신)
 * 2) 기준선 표본이 BASELINE_MIN 이상이고 얼굴이 있으면 raw − 기준선(항목별 중앙값)
 */
export function createExprTracker() {
  const win: Raw[] = [];
  return {
    update(f: Pick<KpFrame, 'handsVisible' | 'face' | 'frameW' | 'frameH'>): KpExpr | undefined {
      if (!f.face) return undefined;
      const raw = exprRaw(f.face, f.frameW, f.frameH);
      if (!raw) return undefined;
      if (!f.handsVisible) {
        win.push(raw);
        if (win.length > BASELINE_WINDOW) win.shift();
      }
      if (win.length < BASELINE_MIN) return undefined;
      const out = {} as KpExpr;
      for (const k of EXPR_KEYS) out[k] = r3(raw[k] - median(win.map((w) => w[k])));
      return out;
    },
    reset() {
      win.length = 0;
    },
  };
}
