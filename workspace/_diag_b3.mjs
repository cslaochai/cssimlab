import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s,p)=>{const r=await db.query(s,p);return r[0]}
for (const r of await q(`SELECT w.ward_name, b.bed_no, b.bed_status, b.patient_id FROM sys_bed b JOIN sys_ward w ON w.ward_id=b.ward_id WHERE (w.ward_name LIKE '%消化内科%' AND b.bed_no IN ('14','15','16')) OR (w.ward_name LIKE '%呼吸内科%' AND b.bed_no IN ('01','02')) OR (w.ward_name LIKE '%心血管内科%' AND b.bed_no='12') ORDER BY w.ward_name, b.bed_no`)) console.log(JSON.stringify(r))
await db.end()
