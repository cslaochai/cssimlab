import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s,p)=>{const r=await db.query(s,p);return r[0]}
for (const w of ['消化内科一病区','呼吸内科一病区','心血管内科一病区']) {
  console.log("=== " + w + " 在用床位 ===")
  for (const r of await q(`SELECT b.bed_no,b.bed_status,b.patient_id FROM sys_bed b JOIN sys_ward w ON w.ward_id=b.ward_id WHERE w.ward_name=? AND b.bed_status=2 ORDER BY b.bed_no LIMIT 6`,[w])) console.log(JSON.stringify(r))
}
console.log("=== 床位状态取值分布 ===")
for (const r of await q(`SELECT bed_status, COUNT(*) c FROM sys_bed GROUP BY bed_status`)) console.log(JSON.stringify(r))
await db.end()
