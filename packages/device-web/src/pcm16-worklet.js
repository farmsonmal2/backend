// AudioWorklet: 입력(sampleRate)을 16kHz Int16으로 바꿔 1,600샘플(100ms, 3,200바이트)씩 보낸다.
// AudioContext를 16kHz로 열면 ratio=1이고 변환만 한다. 아니면 구간 평균으로 다운샘플.
class Pcm16Processor extends AudioWorkletProcessor {
  constructor(options) {
    super();
    const target = (options.processorOptions && options.processorOptions.targetRate) || 16000;
    this.ratio = sampleRate / target;
    this.chunk = 1600;
    this.buf = new Int16Array(this.chunk);
    this.n = 0;
    this.total = 0;
    this.acc = 0;
    this.cnt = 0;
    this.phase = 0;
    this.stopped = false;
    this.port.onmessage = (e) => {
      if (e.data === 'flush') {
        if (this.n > 0) {
          this.buf.fill(0, this.n); // 마지막 묶음은 0으로 채워 3,200바이트 유지
          this.send();
        }
        this.port.postMessage({ type: 'done', samples: this.total });
        this.stopped = true;
      }
    };
  }
  push(v) {
    const s = Math.max(-1, Math.min(1, v));
    this.buf[this.n++] = s < 0 ? s * 0x8000 : s * 0x7fff;
    this.total++;
    if (this.n === this.chunk) this.send();
  }
  send() {
    const out = this.buf.buffer.slice(0);
    this.port.postMessage({ type: 'chunk', pcm: out }, [out]);
    this.n = 0;
  }
  process(inputs) {
    if (this.stopped) return false;
    const ch = inputs[0] && inputs[0][0];
    if (!ch) return true;
    if (Math.abs(this.ratio - 1) < 1e-6) {
      for (let i = 0; i < ch.length; i++) this.push(ch[i]);
    } else {
      for (let i = 0; i < ch.length; i++) {
        this.acc += ch[i];
        this.cnt++;
        this.phase += 1;
        if (this.phase >= this.ratio) {
          this.push(this.acc / this.cnt);
          this.phase -= this.ratio;
          this.acc = 0;
          this.cnt = 0;
        }
      }
    }
    return true;
  }
}
registerProcessor('pcm16', Pcm16Processor);
