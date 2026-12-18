import type { MicCapture } from './types';

export interface MicOptions {
  /** 이미 연 마이크 스트림을 쓸 때 */
  stream?: MediaStream;
}

/** 16kHz 모노 Int16 PCM을 100ms(3,200바이트)씩 넘긴다 (명세서 3.3, 6.2). */
export function createMicCapture(opts: MicOptions = {}): MicCapture {
  let ctx: AudioContext | null = null;
  let node: AudioWorkletNode | null = null;
  let stream: MediaStream | null = null;
  let src: MediaStreamAudioSourceNode | null = null;

  return {
    async start(onChunk) {
      if (ctx) throw new Error('MicCapture already started');
      stream =
        opts.stream ??
        (await navigator.mediaDevices.getUserMedia({
          audio: { channelCount: 1, echoCancellation: true, noiseSuppression: true, autoGainControl: true },
          video: false,
        }));
      try {
        ctx = new AudioContext({ sampleRate: 16000 }); // Chrome은 입력을 자동 리샘플
      } catch {
        ctx = new AudioContext(); // 안 되면 Worklet 안에서 다운샘플
      }
      await ctx.audioWorklet.addModule(new URL('./pcm16-worklet.js', import.meta.url));
      node = new AudioWorkletNode(ctx, 'pcm16', {
        numberOfInputs: 1,
        numberOfOutputs: 1,
        channelCount: 1,
        channelCountMode: 'explicit',
        processorOptions: { targetRate: 16000 },
      });
      node.port.onmessage = (e) => {
        if (e.data.type === 'chunk') onChunk(e.data.pcm as ArrayBuffer);
      };
      src = ctx.createMediaStreamSource(stream);
      const mute = ctx.createGain();
      mute.gain.value = 0; // 출력은 버림. 그래프에 붙어 있어야 process()가 돈다
      src.connect(node).connect(mute).connect(ctx.destination);
      if (ctx.state === 'suspended') await ctx.resume();
    },

    async stop() {
      if (!ctx || !node) return { durationMs: 0 };
      src?.disconnect();
      const samples = await new Promise<number>((resolve) => {
        const t = setTimeout(() => resolve(0), 1000);
        node!.port.addEventListener('message', (e) => {
          if (e.data.type === 'done') { clearTimeout(t); resolve(e.data.samples); }
        });
        node!.port.postMessage('flush');
      });
      await ctx.close();
      if (!opts.stream) stream?.getTracks().forEach((t) => t.stop());
      ctx = null; node = null; src = null; stream = null;
      return { durationMs: Math.round(samples / 16) };
    },
  };
}
