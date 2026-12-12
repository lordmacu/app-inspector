import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { z } from 'zod';
import { toolDefinitions } from '../lib/tools.js';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..');
const dir = path.join(root, 'website/recetas');
const SLUGS = ['primer-vistazo', 'capturar-red', 'rastrear-un-valor', 'migas-de-pan', 'clase-ofuscada', 'vigilar-un-valor', 'falsear-respuesta', 'breakpoints', 'buscar-en-memoria', 'recuperar-clave-hmac', 'cripto-en-memoria', 'captura-tls-nativo', 'red-por-go', 'congelar-proceso', 'anti-tamper-late', 'sin-tocar-text', 'capturas-de-metodo', 'oraculo-de-firma', 'dex-de-memoria', 'quien-lee-un-valor'];
const SECCIONES = ['## Qué vamos a usar', '## La técnica (en general)', '## Consejos'];
const tools = new Map(toolDefinitions().map((t) => [t.name, t]));
const leer = (slug) => {
  const f = path.join(dir, `${slug}.md`);
  assert.ok(fs.existsSync(f), `receta ${slug}: falta website/recetas/${slug}.md`);
  return fs.readFileSync(f, 'utf8');
};

test('recetas: existen las 8 y el índice las enlaza', () => {
  const index = path.join(dir, 'index.md');
  assert.ok(fs.existsSync(index), 'falta website/recetas/index.md');
  const md = fs.readFileSync(index, 'utf8');
  for (const s of SLUGS) {
    leer(s);
    assert.ok(md.includes(`(${s}.md)`), `index.md no enlaza ${s}.md`);
  }
});

for (const slug of SLUGS) {
  test(`receta ${slug}: secciones obligatorias`, () => {
    const lineas = leer(slug).split(/\r?\n/);
    for (const s of SECCIONES) assert.ok(lineas.some((l) => l.trim() === s), `receta ${slug}: falta la sección "${s}"`);
  });

  test(`receta ${slug}: llamadas inspector_ válidas contra su esquema`, () => {
    const md = leer(slug);
    let n = 0;
    for (const [, bloque] of md.matchAll(/```text\r?\n([\s\S]*?)```/g)) {
      for (const linea of bloque.split(/\r?\n/).map((l) => l.trim()).filter((l) => l.startsWith('inspector_'))) {
        n++;
        assert.match(linea, /^inspector_[a-z_]+ \{.*\}$/, `receta ${slug}: línea mal formada: ${linea}`);
        const nombre = linea.slice(0, linea.indexOf(' '));
        const json = linea.slice(nombre.length + 1);
        const def = tools.get(nombre);
        assert.ok(def, `receta ${slug}: ${nombre} no existe`);
        let args;
        try { args = JSON.parse(json); } catch (e) { assert.fail(`receta ${slug}: ${nombre} args inválidos: JSON no válido (${e.message})`); }
        const r = z.object(def.inputSchema).safeParse(args);
        assert.ok(r.success, `receta ${slug}: ${nombre} args inválidos: ${r.success ? '' : r.error.issues.map((i) => `${i.path.join('.')}: ${i.message}`).join('; ')}`);
      }
    }
    assert.ok(n > 0, `receta ${slug}: no tiene ninguna llamada inspector_ en bloques text`);
  });

  test(`receta ${slug}: comentario VERIFICAR`, () => {
    const md = leer(slug);
    if (md.includes('<!-- CONCEPTUAL -->')) return; // receta conceptual: sin secuencia verificable
    assert.match(md, /<!-- VERIFICAR:[\s\S]*?-->/, `receta ${slug}: falta el comentario <!-- VERIFICAR: … --> (o <!-- CONCEPTUAL -->)`);
  });
}
