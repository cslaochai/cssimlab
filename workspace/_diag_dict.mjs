import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })
const [c] = await db.query("SHOW COLUMNS FROM sys_dict_data")
console.log("dict cols:", c.map(x=>x.Field).join(","))
const [d] = await db.query(`SELECT dict_type, dict_value, dict_label FROM sys_dict_data WHERE dict_type LIKE 'OPERATION%' OR dict_type LIKE 'INCISION%' ORDER BY dict_type, dict_sort`)
for (const r of d) console.log(r.dict_type, r.dict_value, r.dict_label)
const [lvl] = await db.query(`SELECT operation_level, COUNT(*) c FROM biz_operation_apply GROUP BY operation_level`)
console.log("各等级台次量：", lvl.map(r => "L" + r.operation_level + "=" + r.c).join(" "))
await db.end()


