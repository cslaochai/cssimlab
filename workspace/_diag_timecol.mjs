import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const [c] = await db.query(`SHOW COLUMNS FROM biz_schedule LIKE '%time%'`)
console.log(c)
const [r] = await db.query(`SELECT employee_post_id, staff_type, shift_id, start_time, end_time FROM biz_schedule WHERE shift_id<>0 AND del_flag=0 LIMIT 3`)
console.log(r)
await db.end()
