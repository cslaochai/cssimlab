import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const [r] = await db.query(`SELECT schedule_date, employee_name, shift_id, duty_status, start_time, end_time, work_minutes, publish_status, create_by
  FROM biz_schedule WHERE del_flag=0 AND org_name='门诊治疗室' AND schedule_date BETWEEN '2026-12-21' AND '2026-12-24' ORDER BY schedule_date, employee_name`)
for (const x of r) console.log(`${x.schedule_date} ${x.employee_name} shift=${x.shift_id} duty=${x.duty_status} ${x.start_time||"-"}~${x.end_time||"-"} ${x.work_minutes}min pub=${x.publish_status} by=${x.create_by}`)
const [mix] = await db.query(`SELECT duty_status, shift_id=0 z, COUNT(*) n FROM biz_schedule WHERE del_flag=0 AND schedule_date BETWEEN '2026-12-21' AND '2026-12-27' GROUP BY duty_status, z`)
console.log("\n全周 duty_status × 是否空班次：", mix)
await db.end()
