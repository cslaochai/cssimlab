import { createRequire } from 'module';
const require = createRequire('C:/Users/10431/.workbuddy/binaries/node/workspace/package.json');
const mysql = require('E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise');

const conn = await mysql.createConnection({
  host: '192.168.88.132', port: 3306, user: 'xz_feng', password: 'Feng123456!',
  database: 'hn_biz_his', supportBigNumbers: true, bigNumberStrings: true, dateStrings: true,
});

const [d1] = await conn.query(`SELECT id, dept_code, dept_name, node_type, dept_type, parent_id, status FROM sys_department
  WHERE dept_name LIKE '%采血%' OR dept_name LIKE '%抽血%' OR dept_name LIKE '%注射%' OR dept_name LIKE '%输液%' OR dept_name LIKE '%导诊%' ORDER BY id`);
console.log('=== 候选科室（采血/注射/输液/导诊） ===');
for (const d of d1) console.log([d.id, d.dept_name, 'node=' + d.node_type, 'type=' + d.dept_type, 'parent=' + d.parent_id].join(' | '));

const [d2] = await conn.query(`SELECT s.station_code, s.station_name, COUNT(a.id) AS assign_cnt, MAX(a.assign_date) AS last_date
  FROM biz_opd_station s LEFT JOIN biz_opd_station_assignment a ON a.station_id = s.id
  GROUP BY s.id, s.station_code, s.station_name ORDER BY s.sort_no`);
console.log('\n=== 各工位派岗记录数 ===');
for (const r of d2) console.log([r.station_code, r.station_name, 'assign=' + r.assign_cnt, 'last=' + (r.last_date || '-')].join(' | '));

await conn.end();
