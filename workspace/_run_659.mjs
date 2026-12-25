import { createRequire } from 'module';
import { readFileSync } from 'fs';
const require = createRequire('C:/Users/10431/.workbuddy/binaries/node/workspace/package.json');
const mysql = require('E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise');

const sqlFile = 'E:/work_source/his_cslk/cslk/docs/03-增量SQL变更/659-公共工位挂归属科室.sql';
const sqlText = readFileSync(sqlFile, 'utf8');

const conn = await mysql.createConnection({
  host: '192.168.88.132', port: 3306, user: 'xz_feng', password: 'Feng123456!',
  database: 'hn_biz_his', supportBigNumbers: true, bigNumberStrings: true,
  dateStrings: true, multipleStatements: true,
});

console.log('执行:', sqlFile);
await conn.query(sqlText);
console.log('SQL 执行完成');

const [rows] = await conn.query(`SELECT s.sort_no, s.station_code, s.station_name, s.station_kind, s.dept_id,
    d.dept_name, s.status, s.required_staff_type, s.capacity
  FROM biz_opd_station s LEFT JOIN sys_department d ON d.id = s.dept_id
  ORDER BY s.sort_no, s.id`);
console.log('\n=== 回填结果 %d 条 ===', rows.length);
for (const r of rows) {
  console.log([r.sort_no, r.station_code, r.station_name, 'kind=' + r.station_kind,
    'dept=' + (r.dept_id ?? 'NULL'), r.dept_name || '跨科公共', 'status=' + r.status].join(' | '));
}

const [idx] = await conn.query(`SHOW INDEX FROM biz_opd_station WHERE Key_name = 'idx_opd_station_dept'`);
console.log('\n索引 idx_opd_station_dept 列:', idx.map(i => i.Column_name).join(','));

await conn.end();
