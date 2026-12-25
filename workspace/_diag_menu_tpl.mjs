import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s, p) => { const r = await db.query(s, p); return r[0] }
const DRY = process.argv.includes("--dry")
const BY = "ai-perm-fix"

const tpl = (await q(`SELECT * FROM sys_menu WHERE id='29391'`))[0]
console.log("模板菜单 29391:", tpl)
const rmCols = await q(`SHOW COLUMNS FROM sys_role_menu`)
console.log("sys_role_menu 列:", rmCols.map((c) => `${c.Field}(${c.Key})`).join(", "))
await db.end()
