import { createRequire } from "module"
import fs from "fs"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host:"192.168.88.132", port:3306, user:"xz_feng", password:"Feng123456!", database:"hn_biz_his", multipleStatements:true, supportBigNumbers:true, bigNumberStrings:true, dateStrings:true })
const sql = fs.readFileSync("E:/work_source/his_cslk/cslk/docs/03-增量SQL变更/668-床旁监护仪补真实床号（6台绑在不存在的床·长期待机）.sql","utf8")
const [res] = await db.query(sql)
console.log("affected:", Array.isArray(res) ? res.filter(r=>r.affectedRows!==undefined).map(r=>r.affectedRows) : res)
const [rows] = await db.query(`SELECT d.device_no,d.bed_no,b.bed_status,b.patient_id FROM biz_iot_device d JOIN sys_ward w ON d.location LIKE CONCAT(w.ward_name,' %') LEFT JOIN sys_bed b ON b.ward_id=w.ward_id AND b.bed_no=d.bed_no WHERE d.device_type='monitor' ORDER BY d.device_no`)
for (const r of rows) console.log(JSON.stringify(r))
await db.end()
