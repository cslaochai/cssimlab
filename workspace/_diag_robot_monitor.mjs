import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s, p) => { const r = await db.query(s, p); return r[0] }

console.log("=== 机器人台账 ===")
for (const r of await q(`SELECT device_no, device_name, device_type, dept_name, location, status, online_status FROM iot_device WHERE device_type='robot' ORDER BY device_no`)) console.log(r)

console.log("\n=== 监护仪台账（前 40） ===")
for (const r of await q(`SELECT device_no, device_name, dept_name, location, status, online_status FROM iot_device WHERE device_type='monitor' ORDER BY device_no LIMIT 40`)) console.log(r)

console.log("\n=== 设备类型分布 ===")
for (const r of await q(`SELECT device_type, COUNT(*) c FROM iot_device GROUP BY device_type ORDER BY c DESC`)) console.log(r)

console.log("\n=== 配送单状态分布 ===")
for (const r of await q(`SELECT status, COUNT(*) c FROM iot_robot_dispatch_order GROUP BY status`)) console.log(r)

console.log("\n=== 最近 15 张配送单 ===")
for (const r of await q(`SELECT order_no, robot_no, from_station, to_station, status, priority, create_time, total_sec, queue_sec, odometer_m FROM iot_robot_dispatch_order ORDER BY id DESC LIMIT 15`)) console.log(r)

await db.end()
