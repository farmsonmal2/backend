// 규약 검사: examples/ 의 모든 메시지를 ws/events 스키마로 검증 (명세서 11.1 contracts-check)
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import Ajv2020 from 'ajv/dist/2020.js';

const dir = path.dirname(fileURLToPath(import.meta.url));
const read = f => JSON.parse(fs.readFileSync(f, 'utf8'));
const walk = d => fs.readdirSync(d, { withFileTypes: true }).flatMap(e => (e.isDirectory() ? walk(path.join(d, e.name)) : [path.join(d, e.name)]));
const BASE = 'https://sonmal.local/contracts/ws';

const ajv = new Ajv2020({ allErrors: true });
const schemas = walk(path.join(dir, 'ws')).filter(f => f.endsWith('.schema.json'));
schemas.forEach(f => ajv.addSchema(read(f)));
const examples = Object.fromEntries(fs.readdirSync(path.join(dir, 'examples')).map(f => [f.replace(/\.json$/, ''), read(path.join(dir, 'examples', f))]));
const validator = msg => ajv.getSchema(`${BASE}/events/${msg.type}.schema.json`);

let fail = 0;
const report = (msg, text) => { fail++; console.error('FAIL', msg, text ?? ''); };

for (const [name, msg] of Object.entries(examples)) {
  const v = validator(msg);
  if (!v) report(name, `no schema for type ${msg.type}`);
  else if (!v(msg)) report(name, JSON.stringify(v.errors));
}
for (const f of schemas.filter(f => f.includes(`${path.sep}events${path.sep}`))) {
  const t = read(f).title;
  if (!Object.values(examples).some(m => m.type === t)) report(t, 'no example');
}

// 일부러 틀린 메시지는 반드시 거부돼야 한다
const mutate = (base, fn) => { const c = structuredClone(examples[base]); fn(c); return c; };
const mustFail = {
  'unknown field': mutate('caption.show.delivered', m => { m.payload.expr = {}; }),
  'delivered without text': mutate('caption.show.delivered', m => { delete m.payload.text; }),
  'waiting without remainingMs': mutate('confirm.status.waiting', m => { delete m.payload.remainingMs; }),
  'noneMatched with picks': mutate('confirm.pick', m => { m.payload.noneMatched = true; }),
  'lh length 62': mutate('kp.frame', m => { m.payload.lh.pop(); }),
  'missing sessionId': mutate('recog.state', m => { delete m.sessionId; }),
  'null instead of omitted key': mutate('caption.show.verifying', m => { m.payload.text = null; }),
  'mood statement instead of omitted': mutate('caption.show.question', m => { m.payload.mood = 'statement'; }),
  'mood without moodConf': mutate('caption.show.question', m => { delete m.payload.moodConf; }),
  'moodConf without mood': mutate('caption.show.delivered', m => { m.payload.moodConf = 'low'; }),
};
for (const [name, msg] of Object.entries(mustFail)) if (validator(msg)(msg)) report(`should reject: ${name}`);

console.log(fail ? `${fail} failure(s)` : `ok: ${Object.keys(examples).length} examples, ${Object.keys(mustFail).length} rejections`);
process.exit(fail ? 1 : 0);
