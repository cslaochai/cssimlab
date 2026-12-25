import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host:"192.168.88.132", port:3306, user:"xz_feng", password:"Feng123456!", database:"hn_biz_his", supportBigNumbers:true, bigNumberStrings:true, dateStrings:true })
const q = async (s,p)=>{const r=await db.query(s,p);return r[0]}
console.log("=== 两台车台账对比 ===")
for (const r of await q(`SELECT device_no,device_name,dept_name,location,area_type,bed_no,fw_version,online,enabled,create_by,create_time,last_state,remark FROM biz_iot_device WHERE device_no IN ('RBT-01','EQ000005')`)) console.log(JSON.stringify(r))
console.log("=== EQ000005 接过的配送单 ===")
for (const r of await q(`SELECT order_no,from_station,to_station,status,create_time,complete_time FROM biz_robot_dispatch_order WHERE robot_no='EQ000005' ORDER BY id DESC LIMIT 8`)) console.log(JSON.stringify(r))
console.log("=== 今天各车接单数 ===")
for (const r of await q(`SELECT robot_no,COUNT(*) c FROM biz_robot_dispatch_order WHERE create_time>='2026-12-24 00:00:00' GROUP BY robot_no ORDER BY c DESC`)) console.log(JSON.stringify(r))
await db.end()
