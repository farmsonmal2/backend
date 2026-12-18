import {
  createMicCapture,
  createRecorder,
  createReplaySource,
  createWebcamSource,
  recordingFileName,
  type KeypointSource,
  type KpFrame,
  type KpRecording,
  type MicCapture,
  type Mood,
} from '../src';

const $ = <T extends HTMLElement>(id: string) => document.getElementById(id) as T;
const video = $<HTMLVideoElement>('video');
const canvas = $<HTMLCanvasElement>('overlay');
const ctx = canvas.getContext('2d')!;
const log = (s: string) => { $('log').textContent = `${new Date().toLocaleTimeString()} ${s}\n` + $('log').textContent; };

// ---------- 그리기 ----------
const HAND_EDGES = [[0,1],[1,2],[2,3],[3,4],[0,5],[5,6],[6,7],[7,8],[5,9],[9,10],[10,11],[11,12],[9,13],[13,14],[14,15],[15,16],[13,17],[17,18],[18,19],[19,20],[0,17]];
const POSE_EDGES = [[11,12],[11,13],[13,15],[12,14],[14,16],[11,23],[12,24],[23,24],[15,17],[15,19],[16,18],[16,20]];

function pts(a: number[] | undefined) {
  const out: [number, number][] = [];
  if (a) for (let i = 0; i < a.length; i += 3) out.push([a[i] * canvas.width, a[i + 1] * canvas.height]);
  return out;
}
function drawSet(p: [number, number][], color: string, edges?: number[][], r = 3) {
  ctx.strokeStyle = ctx.fillStyle = color;
  if (edges) for (const [a, b] of edges) if (p[a] && p[b]) { ctx.beginPath(); ctx.moveTo(...p[a]); ctx.lineTo(...p[b]); ctx.stroke(); }
  for (const q of p) { ctx.beginPath(); ctx.arc(q[0], q[1], r, 0, 7); ctx.fill(); }
}
// 캔버스는 CSS로 반전되므로 글자는 다시 뒤집어 그린다
function label(text: string, x: number, y: number, color: string, size = 10) {
  ctx.save(); ctx.translate(x, y); ctx.scale(-1, 1);
  ctx.fillStyle = color; ctx.font = `bold ${size}px sans-serif`; ctx.fillText(text, 4, -4);
  ctx.restore();
}
function draw(f: KpFrame) {
  ctx.clearRect(0, 0, canvas.width, canvas.height);
  drawSet(pts(f.pose), '#ffffff', POSE_EDGES, 2);
  const lh = pts(f.lh), rh = pts(f.rh);
  drawSet(lh, '#2ecc71', HAND_EDGES); if (lh[0]) label('L', lh[0][0], lh[0][1], '#2ecc71', 22);
  drawSet(rh, '#3498db', HAND_EDGES); if (rh[0]) label('R', rh[0][0], rh[0][1], '#3498db', 22);
  const face = pts(f.face);
  drawSet(face, '#F2C230', undefined, 2);
  if ($<HTMLInputElement>('faceIdx').checked) face.forEach((q, i) => label(String(i), q[0], q[1], '#F2C230', 9));
}

// ---------- 소스 ----------
let source: KeypointSource | null = null;
let recorder: ReturnType<typeof createRecorder> | null = null;
let lastRec: KpRecording | null = null;
const lens = (f: KpFrame) => `lh=${f.lh?.length ?? '-'} rh=${f.rh?.length ?? '-'} pose=${f.pose.length} face=${f.face?.length ?? '-'}`;
let lastFrame: KpFrame | null = null;

const bar = (v: number) => { const n = Math.max(-10, Math.min(10, Math.round(v * 50))); return n >= 0 ? ' '.repeat(10) + '|' + '#'.repeat(n) : ' '.repeat(10 + n) + '#'.repeat(-n) + '|'; };
function showExpr(f: KpFrame) {
  const e = f.expr;
  $('expr').textContent = e
    ? Object.entries(e).map(([k, v]) => `${k.padEnd(9)} ${v.toFixed(3).padStart(7)} ${bar(v)}`).join('\n')
    : `expr: - (${f.face ? '기준선 준비 중: 손을 내리고 정면' : '얼굴 없음'})`;
}

function onFrame(f: KpFrame) {
  lastFrame = f;
  draw(f);
  showExpr(f);
  recorder?.push(f);
}

$('camStart').onclick = async () => {
  source?.stop();
  source = createWebcamSource(video, {
    thread: $<HTMLSelectElement>('thread').value as 'auto',
    poseModel: $<HTMLSelectElement>('pose').value as 'lite',
    swapHandedness: $<HTMLInputElement>('swap').checked,
    // 녹화 도구: 손이 잠깐 안 잡혀도 2fps로 떨어지지 않게 (학습 데이터에 500ms 구멍 방지)
    fpsIdle: 30,
    onStats: (s) => {
      $('stats').textContent =
        `${s.thread}/${s.delegate} | emit ${s.emitFps.toFixed(1)}fps | detect ${s.detectMs.toFixed(1)}ms | ` +
        `frame→onFrame ${s.latencyMs.toFixed(1)}ms | faceStride ${s.faceStride} | dropped ${s.dropped}` +
        `\n손 있을 때 hand ${s.msHand.toFixed(1)} / pose ${s.msPose.toFixed(1)} / face ${s.msFace.toFixed(1)} ms` +
        (lastFrame ? `\n#${lastFrame.frameId} ${lastFrame.frameW}x${lastFrame.frameH}${lastFrame.frameW === 1280 && lastFrame.frameH === 720 ? '' : ' ⚠ 1280x720 아님'} hands=${lastFrame.handsVisible} ${lens(lastFrame)}` : '');
    },
  });
  try { await source.start(onFrame); log('카메라 시작'); } catch (e) { log(`카메라 실패: ${e}`); }
};
$('camStop').onclick = () => { source?.stop(); source = null; log('카메라 정지'); };

// ---------- 녹화 ----------
// 회차는 파일 이름이 같은 묶음(kind·glosses·mood·시나리오·signer)마다 따로 센다
const takeKey = () => ['take', ...['kind', 'glosses', 'mood', 'scenario', 'signer'].map((id) => $<HTMLInputElement>(id).value.trim())].join(':');
const refreshTake = () => { $<HTMLInputElement>('take').value = localStorage.getItem(takeKey()) ?? '1'; };
for (const id of ['kind', 'glosses', 'mood', 'scenario', 'signer']) $(id).onchange = refreshTake;
refreshTake();

$('recStart').onclick = () => {
  if (!source) return log('카메라를 먼저 시작하세요');
  if ($<HTMLInputElement>('glosses').value.split(',').some((g) => g.trim().includes(' ')))
    return log('glosses는 쉼표로 나눠 주세요 (예: 장애인연금, 상담, 오다)');
  if (!$<HTMLInputElement>('consent').checked && !confirm('동의 없이 녹화합니다. 이 파일은 학습·시험에 쓰이지 않습니다. 계속할까요?')) return;
  try {
    recorder = createRecorder({
      kind: $<HTMLSelectElement>('kind').value as 'word',
      glosses: $<HTMLInputElement>('glosses').value.split(',').map((s) => s.trim()).filter(Boolean),
      signer: $<HTMLInputElement>('signer').value.trim(),
      consent: $<HTMLInputElement>('consent').checked,
      mood: ($<HTMLSelectElement>('mood').value || undefined) as Mood | undefined,
    });
    log('녹화 시작');
  } catch (e) { log(String(e)); }
};
$('recStop').onclick = () => {
  if (!recorder) return;
  lastRec = recorder.finish();
  recorder = null;
  // sentence는 segments를 비워 둔다: 학습 때 분할기 구간 수 == glosses 수이면 순서대로 라벨 (check_recordings.py로 확인)
  $<HTMLTextAreaElement>('segments').value = JSON.stringify(lastRec.segments, null, 1);
  if (lastRec.kind === 'sentence' && !lastRec.mood) log('⚠ sentence 녹화는 mood를 고르세요 (보통 statement)');
  const dur = lastRec.frames.length ? lastRec.frames.at(-1)!.captureTs - lastRec.frames[0].captureTs : 0;
  log(`녹화 끝: ${lastRec.frames.length}프레임, ${dur}ms, fps≈${lastRec.fps}, mood=${lastRec.mood ?? '-'}, 영상 ${lastRec.frames[0]?.frameW ?? '-'}x${lastRec.frames[0]?.frameH ?? '-'}. segments 확인 후 저장`);
};
$('save').onclick = () => {
  if (!lastRec) return;
  try { lastRec.segments = JSON.parse($<HTMLTextAreaElement>('segments').value); } catch { return log('segments JSON 오류'); }
  if (lastRec.segments.some((s) => s.endMs <= s.startMs)) return log('segments: endMs > startMs 여야 합니다');
  const take = Number($<HTMLInputElement>('take').value) || 1;
  const name = recordingFileName(lastRec, take, $<HTMLInputElement>('scenario').value.trim() || undefined);
  const a = document.createElement('a');
  a.href = URL.createObjectURL(new Blob([JSON.stringify(lastRec)], { type: 'application/json' }));
  a.download = name; a.click(); URL.revokeObjectURL(a.href);
  localStorage.setItem(takeKey(), String(take + 1)); refreshTake();
  log(`저장: ${name} → data/recordings/ 로 옮기세요`);
};

// ---------- 재생 ----------
$<HTMLInputElement>('replayFile').onchange = async (e) => {
  const file = (e.target as HTMLInputElement).files?.[0];
  if (!file) return;
  const rec = JSON.parse(await file.text()) as KpRecording;
  source?.stop();
  source = createReplaySource(rec, { onEnd: () => log('재생 끝') });
  await source.start(onFrame);
  log(`재생: ${file.name} (${rec.frames.length}프레임, ${rec.glosses.join(' ')})`);
};
$('replayStop').onclick = () => { source?.stop(); };

// ---------- 마이크 ----------
let mic: MicCapture | null = null;
let chunks: ArrayBuffer[] = [];
$('micStart').onclick = async () => {
  chunks = []; mic = createMicCapture();
  await mic.start((pcm) => chunks.push(pcm));
  log('녹음 중…');
};
$('micStop').onclick = async () => {
  if (!mic) return;
  const { durationMs } = await mic.stop(); mic = null;
  const sizes = new Set(chunks.map((c) => c.byteLength));
  log(`녹음 끝: ${durationMs}ms, 청크 ${chunks.length}개 (기대 ≈${Math.ceil(durationMs / 100)}), 크기 ${[...sizes].join('/')}B`);
  const pcm = new Int16Array(chunks.reduce((n, c) => n + c.byteLength / 2, 0));
  let o = 0; for (const c of chunks) { pcm.set(new Int16Array(c), o); o += c.byteLength / 2; }
  const ac = new AudioContext();
  const buf = ac.createBuffer(1, pcm.length, 16000);
  const ch = buf.getChannelData(0); for (let i = 0; i < pcm.length; i++) ch[i] = pcm[i] / 0x8000;
  const s = ac.createBufferSource(); s.buffer = buf; s.connect(ac.destination); s.start();
};
