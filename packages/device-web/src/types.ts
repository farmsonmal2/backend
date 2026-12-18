// 명세서 v1.1 6.2 / 6.3 그대로. 바꾸려면 [contract] PR.

export interface KpFrame {
  frameId: number;
  captureTs: number; // epoch ms
  frameW: number; // 영상 가로 px (v1.1)
  frameH: number; // 영상 세로 px (v1.1)
  handsVisible: boolean;
  lh?: number[]; // 63
  rh?: number[]; // 63
  pose: number[]; // 75
  face?: number[]; // 120
  /** 선택 필드 (contracts/expr-mood.md, 유현 합의 중). 기준선 없음·얼굴 없음이면 키 없음 */
  expr?: KpExpr;
}

/** 표정 값: 사람별 기준선 대비 변화량, 단위 = 눈 사이 거리 비율, 소수 3자리 */
export interface KpExpr {
  browUp: number;
  browDown: number;
  eyeWide: number;
  headYaw: number;
  headPitch: number;
}

export type Mood = 'statement' | 'question' | 'negation' | 'negQuestion';

export interface KeypointSource {
  start(onFrame: (f: KpFrame) => void): Promise<void>;
  stop(): void;
}

export interface MicCapture {
  start(onChunk: (pcm: ArrayBuffer) => void): Promise<void>;
  stop(): Promise<{ durationMs: number }>;
}

export interface KpSegment {
  gloss: string;
  startMs: number; // 녹화 시작 기준
  endMs: number;
}

export interface KpRecording {
  format: 'sonmal-kp';
  version: 1;
  kind: 'word' | 'sentence';
  glosses: string[];
  signer: string; // P01 ... 이름 금지
  consent: boolean;
  recordedAt: string; // ISO 8601
  fps: number;
  /** 선택: 녹화 때 의도한 문장 유형 (mood 정답 데이터) */
  mood?: Mood;
  segments: KpSegment[];
  frames: KpFrame[];
}

export const LEN = { hand: 63, pose: 75, face: 120 } as const;
