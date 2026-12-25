import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s,p)=>{const r=await db.query(s,p);return r[0]}
console.log("=== ICU 床位占用 ===")
for (const r of await q(`SELECT b.bed_no,b.bed_status,b.patient_id,b.ward_id FROM sys_bed b JOIN sys_ward w ON w.id=b.ward_id WHERE w.ward_name LIKE '%重症%' ORDER BY b.bed_no`)) console.log(JSON.stringify(r))
console.log("=== 全院病区（前 15）床位数 ===")
for (const r of await q(`SELECT w.ward_name, COUNT(b.bed_id) beds FROM sys_ward w LEFT JOIN sys_bed b ON b.ward_id=w.id GROUP BY w.ward_name ORDER BY beds DESC LIMIT 15`)) console.log(JSON.stringify(r))
await db.end()
