import { createRequire } from 'module';
const require = createRequire('C:/Users/10431/.workbuddy/binaries/node/workspace/package.json');
const mysql = require('E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise');

const conn = await mysql.createConnection({
  host: '192.168.88.132', port: 3306, user: 'xz_feng', password: 'Feng123456!',
  database: 'hn_biz_his', supportBigNumbers: true, bigNumberStrings: true, dateStrings: true,
});

const targets = [19580117, 19580116, 19580043, 19580114, 19580115];
const [kids] = await conn.query(
  `SELECT parent_id, id, dept_name, node_type FROM sys_department WHERE parent_id IN (?) ORDER BY parent_id, id`,
  [targets]);
const byParent = {};
for (const k of kids) (byParent[k.parent_id] ||= []).push(k);

console.log('=== 目标科室是否叶子（LEAF 模式下非叶子会被标记为不可选） ===');
for (const t of targets) {
  const list = byParent[t] || [];
  console.log(`${t}: 子科室 ${list.length} 个 ${list.map(x => x.dept_name + '(node=' + x.node_type + ')').join(', ')}`);
}

await conn.end();
