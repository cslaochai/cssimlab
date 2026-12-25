import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s,p)=>{const r=await db.query(s,p);return r[0]}
console.log("=== 重症医学科 床位使用 ===")
for (const r of await q(`SELECT b.ward_name, COUNT(*) beds, SUM(CASE WHEN b.status=1 THEN 1 ELSE 0 END) used FROM sys_bed b WHERE b.ward_name LIKE '%重症%' GROUP BY b.ward_name`)) console.log(JSON.stringify(r))
console.log("=== 全院病区床位使用 TOP ===")
for (const r of await q(`SELECT ward_name, COUNT(*) beds, SUM(CASE WHEN status=1 THEN 1 ELSE 0 END) used FROM sys_bed GROUP BY ward_name ORDER BY beds DESC LIMIT 12`)) console.log(JSON.stringify(r))
console.log("=== 各设备类别的病区分布（monitor/bed/respirator） ===")
for (const r of await q(`SELECT device_type, dept_name, COUNT(*) c FROM biz_iot_device WHERE device_type IN ('monitor','bed','respirator','infusion') GROUP BY device_type, dept_name ORDER BY device_type, c DESC`)) console.log(JSON.stringify(r))
await db.end()
