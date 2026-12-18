// packages/device-web — 프론트가 import 하는 유일한 지점 (명세서 6.2)
export type { KpFrame, KpExpr, Mood, KeypointSource, MicCapture, KpRecording, KpSegment } from './types';
export { createExprTracker, exprRaw } from './expr';
export { createWebcamSource, type WebcamSourceOptions, type WebcamStats } from './webcam';
export { createReplaySource, type ReplayOptions } from './replay';
export { createMicCapture, type MicOptions } from './mic';
export { createRecorder, autoWordSegment, recordingFileName, type RecordingMeta } from './recorder';
