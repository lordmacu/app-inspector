import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { provisionHelperAgent } from '../lib/helperagent.js';

test('provisionHelperAgent copia una vez y no sobreescribe', () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'helperagent-'));
  try {
    const dest = path.join(tmp, '.claude', 'agents', 'inspector-experto.md');
    const src = fs.readFileSync(fileURLToPath(new URL('../agent/inspector-experto.md', import.meta.url)));
    const r1 = provisionHelperAgent({ destRoot: tmp });
    assert.equal(r1.provisioned, true); assert.equal(r1.already, false);
    assert.deepEqual(fs.readFileSync(dest), src);
    fs.writeFileSync(dest, 'basura');
    const r2 = provisionHelperAgent({ destRoot: tmp });
    assert.equal(r2.already, true); assert.equal(r2.provisioned, false);
    assert.equal(fs.readFileSync(dest, 'utf8'), 'basura');
  } finally { fs.rmSync(tmp, { recursive: true, force: true }); }
});
