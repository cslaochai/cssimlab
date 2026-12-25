import { createRequire } from 'module';
import { readFileSync } from 'fs';
const require = createRequire('E:/work_source/his_cslk/cslk/source/front/package.json');
const sfc = require('E:/work_source/his_cslk/cslk/source/front/node_modules/@vue/compiler-sfc');

const files = [
  'E:/work_source/his_cslk/cslk/source/front/src/views/schedule/OpdStationEdit.vue',
  'E:/work_source/his_cslk/cslk/source/front/src/views/schedule/ShiftDictView.vue',
  'E:/work_source/his_cslk/cslk/source/front/src/views/nurse/NurseScheduleCellEdit.vue',
];

let bad = 0;
for (const f of files) {
  const src = readFileSync(f, 'utf8');
  const { descriptor, errors } = sfc.parse(src, { filename: f });
  const name = f.split('/').pop();
  if (errors.length) {
    bad++;
    console.log(`[FAIL] ${name} parse:`, errors.map(e => e.message).join('; '));
    continue;
  }
  try {
    if (descriptor.script || descriptor.scriptSetup) {
      sfc.compileScript(descriptor, { id: name });
    }
    if (descriptor.template) {
      const r = sfc.compileTemplate({
        source: descriptor.template.content,
        filename: f,
        id: name,
        compilerOptions: { mode: 'module' },
      });
      if (r.errors.length) {
        bad++;
        console.log(`[FAIL] ${name} template:`, r.errors.map(e => e.message || e).join('; '));
        continue;
      }
    }
    console.log(`[OK] ${name}`);
  } catch (e) {
    bad++;
    console.log(`[FAIL] ${name}:`, e.message);
  }
}
console.log(bad === 0 ? '\n全部通过' : `\n${bad} 个文件有问题`);
