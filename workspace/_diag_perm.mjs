import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const [t] = await db.query("SELECT table_name FROM information_schema.tables WHERE table_schema='hn_biz_his' AND (table_name LIKE '%perm%' OR table_name LIKE '%menu%' OR table_name LIKE '%role%')")
console.log("相关表：", t.map(r => r.TABLE_NAME).join(", "))

for (const name of t.map(r => r.TABLE_NAME)) {
  const [c] = await db.query("SHOW COLUMNS FROM `" + name + "`")
  console.log("\n" + name + ": " + c.map(x => x.Field).join(", "))
}
await db.end()
