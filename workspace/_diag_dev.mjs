import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s,p)=>{const r=await db.query(s,p);return r[0]}
const cols = async (t)=> (await q(`SELECT COLUMN_NAME c FROM information_schema.columns WHERE table_schema='hn_biz_his' AND TABLE_NAME=? ORDER BY ORDINAL_POSITION`,[t])).map(r=>r.c).join(",")
console.log("biz_iot_device: " + await cols('biz_iot_device'))
console.log("biz_robot_dispatch_order: " + await cols('biz_robot_dispatch_order'))
console.log("\n=== 设备类型分布 ===")
for (const r of await q(`SELECT device_type, COUNT(*) c FROM biz_iot_device GROUP BY device_type ORDER BY c DESC`)) console.log(JSON.stringify(r))
console.log("\n=== 机器人台账 ===")
for (const r of await q(`SELECT * FROM biz_iot_device WHERE device_type='robot'`)) console.log(JSON.stringify(r))
await db.end()
