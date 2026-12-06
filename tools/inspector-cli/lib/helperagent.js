import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

// Copia el subagente inspector-experto a <destRoot>/.claude/agents/ si falta (nunca sobreescribe).
export function provisionHelperAgent({ destRoot = process.cwd(), srcPath } = {}) {
  const src = srcPath ?? fileURLToPath(new URL('../agent/inspector-experto.md', import.meta.url));
  const dest = path.join(destRoot, '.claude', 'agents', 'inspector-experto.md');
  if (fs.existsSync(dest)) return { provisioned: false, already: true, path: dest };
  fs.mkdirSync(path.dirname(dest), { recursive: true });
  fs.copyFileSync(src, dest);
  return { provisioned: true, already: false, path: dest };
}
