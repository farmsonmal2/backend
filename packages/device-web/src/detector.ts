// MediaPipe 세 Landmarker를 묶어 한 번에 돌린다. Worker와 메인 스레드에서 같은 코드를 쓴다.
import {
  FaceLandmarker,
  FilesetResolver,
  HandLandmarker,
  PoseLandmarker,
  type NormalizedLandmark,
} from '@mediapipe/tasks-vision';
import face40 from '../../../contracts/face40.json';

export interface DetectorOptions {
  /** public/mediapipe 의 URL. 예: '/mediapipe' */
  assetBase: string;
  delegate?: 'GPU' | 'CPU';
  poseModel?: 'lite' | 'full';
  /**
   * MediaPipe 손 판정 Left/Right를 뒤집을지. 2026-12-18 웹캠 점검(tasks-vision 0.10.21, 반전 안 한 원본 입력)에서
   * MediaPipe 판정이 이미 농인 본인 기준과 같았으므로 기본값 false. (명세서 6.1: 오른손만 들고 rh로 잡히는지 확인 후 고정)
   */
  swapHandedness?: boolean;
}

export interface DetectRequest {
  image: ImageBitmap | HTMLVideoElement;
  ts: number; // detectForVideo용 단조 증가 시각 (performance.now())
  /** 손이 안 보여도 Pose·Face까지 돌릴지 (유휴 2fps 프레임) */
  forceFull: boolean;
  /** 손이 보여도 Face를 건너뛸지 (느릴 때 pose와 번갈아) */
  skipFace: boolean;
  /** 손이 보여도 Pose를 건너뛸지 (느릴 때 face와 번갈아) */
  skipPose?: boolean;
}

export interface DetectResult {
  lh?: number[];
  rh?: number[];
  pose?: number[];
  face?: number[];
  ranPose: boolean;
  ranFace: boolean;
  ms: number;
  /** 모델별 시간 (점검용) */
  msHand?: number;
  msPose?: number;
  msFace?: number;
}

const FACE_IDX: number[] = face40.indices;
const r4 = (v: number) => Math.round(v * 1e4) / 1e4 + 0; // +0: -0 제거

function flat(points: NormalizedLandmark[], idx?: number[]): number[] {
  const out: number[] = [];
  const pick = idx ?? points.map((_, i) => i);
  for (const i of pick) {
    const p = points[i];
    out.push(r4(p.x), r4(p.y), r4(p.z));
  }
  return out;
}

export class Detector {
  private constructor(
    private hand: HandLandmarker,
    private pose: PoseLandmarker,
    private face: FaceLandmarker,
    private swap: boolean,
    /** 실제로 잡힌 실행 장치 */
    readonly delegate: 'GPU' | 'CPU',
  ) {}

  static async create(o: DetectorOptions): Promise<Detector> {
    const fileset = await FilesetResolver.forVisionTasks(`${o.assetBase}/wasm`);
    const make = async (delegate: 'GPU' | 'CPU') => {
      const base = (file: string) => ({ modelAssetPath: `${o.assetBase}/${file}`, delegate });
      return Promise.all([
        HandLandmarker.createFromOptions(fileset, {
          baseOptions: base('hand_landmarker.task'),
          runningMode: 'VIDEO',
          numHands: 2,
        }),
        PoseLandmarker.createFromOptions(fileset, {
          baseOptions: base(`pose_landmarker_${o.poseModel ?? 'lite'}.task`),
          runningMode: 'VIDEO',
          numPoses: 1,
        }),
        FaceLandmarker.createFromOptions(fileset, {
          baseOptions: base('face_landmarker.task'),
          runningMode: 'VIDEO',
          numFaces: 1,
        }),
      ] as const);
    };
    let parts;
    let used: 'GPU' | 'CPU' = o.delegate ?? 'GPU';
    try {
      parts = await make(used);
    } catch (e) {
      if (used === 'CPU') throw e;
      console.warn('[device-web] GPU delegate 실패, CPU로 전환', e);
      used = 'CPU';
      parts = await make('CPU');
    }
    return new Detector(parts[0], parts[1], parts[2], o.swapHandedness ?? false, used);
  }

  detect(req: DetectRequest): DetectResult {
    const t0 = performance.now();
    const res: DetectResult = { ranPose: false, ranFace: false, ms: 0 };

    const h = this.hand.detectForVideo(req.image, req.ts);
    res.msHand = performance.now() - t0;
    h.landmarks.forEach((lm, i) => {
      const label = h.handedness[i]?.[0]?.categoryName; // 'Left' | 'Right'
      let side: 'lh' | 'rh' = (label === 'Left') !== this.swap ? 'lh' : 'rh';
      if (res[side]) side = side === 'lh' ? 'rh' : 'lh'; // 둘 다 같은 쪽으로 판정되면 남은 쪽에 넣음
      if (!res[side]) res[side] = flat(lm);
    });

    const hands = !!(res.lh || res.rh);
    if (hands || req.forceFull) {
      // 손이 보이는데 느릴 때는 pose와 face를 프레임마다 번갈아 돌린다 (쉬는 쪽은 webcam.ts가 직전 값을 씀)
      if (!(hands && req.skipPose)) {
        const t2 = performance.now();
        const p = this.pose.detectForVideo(req.image, req.ts);
        res.msPose = performance.now() - t2;
        res.ranPose = true;
        if (p.landmarks[0]) res.pose = flat(p.landmarks[0].slice(0, 25));
      }
      if (!(hands && req.skipFace)) {
        const t3 = performance.now();
        const f = this.face.detectForVideo(req.image, req.ts);
        res.msFace = performance.now() - t3;
        res.ranFace = true;
        if (f.faceLandmarks[0]) res.face = flat(f.faceLandmarks[0], FACE_IDX);
      }
    }
    res.ms = performance.now() - t0;
    return res;
  }

  close() {
    this.hand.close();
    this.pose.close();
    this.face.close();
  }
}
