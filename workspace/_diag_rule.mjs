import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const [rc] = await db.query("SHOW COLUMNS FROM biz_staff_plan_rule")
console.log("rule cols:", rc.map(x => x.Field).join(","))
const [r1] = await db.query(`SELECT * FROM biz_staff_plan_rule WHERE org_id IN ('19580115','19580114') OR org_type = 1`)
console.log("rule rows(门诊):", JSON.stringify(r1, null, 1))

const [rc2] = await db.query("SELECT org_type, COUNT(*) c FROM biz_staff_plan_rule GROUP BY org_type")
console.log("rule by org_type:", JSON.stringify(rc2))

const [shc] = await db.query("SHOW COLUMNS FROM biz_shift")
console.log("shift cols:", shc.map(x => x.Field).join(","))
const [sh] = await db.query(`SELECT * FROM biz_shift WHERE del_flag = 0 AND (dept_id IN ('19580115','19580114') OR use_scope IS NOT NULL) ORDER BY dept_id, shift_name LIMIT 40`)
console.log("shifts:", JSON.stringify(sh, null, 1))

await db.end()
