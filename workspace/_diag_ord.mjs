import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s,p)=>{const r=await db.query(s,p);return r[0]}
console.log("=== 配送单状态分布 ===")
for (const r of await q(`SELECT status, COUNT(*) c FROM biz_robot_dispatch_order GROUP BY status`)) console.log(JSON.stringify(r))
console.log("\n=== 最近 20 张单 ===")
for (const r of await q(`SELECT order_no,robot_no,from_station,to_station,status,priority,create_time,complete_time,total_sec,queue_sec,ride_sec,odometer_m FROM biz_robot_dispatch_order ORDER BY id DESC LIMIT 20`)) console.log(JSON.stringify(r))
console.log("\n=== 监护仪台账 ===")
for (const r of await q(`SELECT device_no,device_name,dept_name,location,bed_no,last_state,enabled FROM biz_iot_device WHERE device_type='monitor' ORDER BY device_no`)) console.log(JSON.stringify(r))
await db.end()
