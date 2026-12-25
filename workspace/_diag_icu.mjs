import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s,p)=>{const r=await db.query(s,p);return r[0]}
console.log("=== 重症医学科 床位 ===")
for (const r of await q(`SELECT d.dept_name, COUNT(*) beds, SUM(CASE WHEN b.bed_status=1 THEN 1 ELSE 0 END) occupied FROM sys_bed b JOIN sys_dept d ON d.id=b.dept_id WHERE d.dept_name LIKE '%重症%' GROUP BY d.dept_name`)) console.log(JSON.stringify(r))
console.log("=== ICU 各床占用明细 ===")
for (const r of await q(`SELECT b.bed_no, b.bed_status, b.patient_id FROM sys_bed b JOIN sys_dept d ON d.id=b.dept_id WHERE d.dept_name LIKE '%重症%' ORDER BY b.bed_no`)) console.log(JSON.stringify(r))
await db.end()
