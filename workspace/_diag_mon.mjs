import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s,p)=>{const r=await db.query(s,p);return r[0]}
console.log("=== 全部监护仪台账 ===")
for (const r of await q(`SELECT device_no,device_name,dept_name,location,bed_no FROM biz_iot_device WHERE device_type='monitor' ORDER BY device_no`)) console.log(JSON.stringify(r))
await db.end()
