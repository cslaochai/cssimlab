import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true })

const [t] = await db.query(`SELECT table_name AS tn FROM information_schema.tables WHERE table_schema = DATABASE() AND (table_name LIKE '%oper%' OR table_name LIKE '%surg%')`)
console.log("表:", t.map(x => x.tn).join(", "))

for (const tb of t.map(x => x.tn)) {
  try { const [[c]] = await db.query(`SELECT COUNT(*) n FROM \`${tb}\``); console.log(`${tb}: ${c.n} 行`) } catch (e) { console.log(tb, e.message) }
}

await db.end()
