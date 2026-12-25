import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s,p)=>{const r=await db.query(s,p);return r[0]}
for (const r of await q(`SELECT order_no,robot_no,status,create_time,complete_time,total_sec FROM biz_robot_dispatch_order WHERE create_time >= '2026-12-24 13:00:00' ORDER BY id DESC LIMIT 22`)) console.log(JSON.stringify(r))
console.log("--- 今日各状态 ---")
for (const r of await q(`SELECT status, COUNT(*) c FROM biz_robot_dispatch_order WHERE create_time>='2026-12-24 00:00:00' GROUP BY status`)) console.log(JSON.stringify(r))
console.log("--- 今日异常原因样本 ---")
for (const r of await q(`SELECT order_no,robot_no,status,create_time,complete_time,total_sec,remark FROM biz_robot_dispatch_order WHERE status=6 AND create_time>='2026-12-24 00:00:00' ORDER BY id DESC LIMIT 10`)) console.log(JSON.stringify(r))
await db.end()
