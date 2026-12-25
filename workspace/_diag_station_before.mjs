import { createRequire } from 'module';
const require = createRequire('C:/Users/10431/.workbuddy/binaries/node/workspace/package.json');
const mysql = require('E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise');

const conn = await mysql.createConnection({
  host: '192.168.88.132', port: 3306, user: 'xz_feng', password: 'Feng123456!',
  database: 'hn_biz_his', supportBigNumbers: true, bigNumberStrings: true, dateStrings: true,
});

const [cols] = await conn.query(`SHOW COLUMNS FROM biz_opd_station`);
console.log('=== biz_opd_station 列 ===');
for (const c of cols) console.log([c.Field, c.Type, c.Null, c.Key, c.Default].join(' | '));

const [idx] = await conn.query(`SHOW INDEX FROM biz_opd_station`);
console.log('\n=== 索引 ===');
for (const i of idx) console.log([i.Key_name, i.Seq_in_index, i.Column_name, i.Non_unique].join(' | '));

const [rows] = await conn.query(`SELECT id, station_code, station_name, station_kind, required_staff_type, capacity, sort_no, status, remark FROM biz_opd_station ORDER BY sort_no, id`);
console.log('\n=== 工位 %d 条 ===', rows.length);
for (const r of rows) console.log([r.sort_no, r.station_code, r.station_name, 'kind=' + r.station_kind, 'staff=' + r.required_staff_type, 'cap=' + r.capacity, 'status=' + r.status].join(' | '));

const [depts] = await conn.query(`SELECT id, dept_code, dept_name, node_type, dept_type, parent_id, status FROM sys_department WHERE id IN (19580043,19580045,19580096,19580114,19580115,19580116,19580117,19580079,19580095) ORDER BY id`);
console.log('\n=== 相关科室 ===');
for (const d of depts) console.log([d.id, d.dept_code, d.dept_name, 'node=' + d.node_type, 'type=' + d.dept_type, 'parent=' + d.parent_id, 'st=' + d.status].join(' | '));

await conn.end();
