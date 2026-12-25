import { createRequire } from "module"
const require = createRequire("C:/Users/10431/.workbuddy/binaries/node/workspace/package.json")
const mysql = require("E:/work_source/his_cslk/cslk/workspace/node_modules/mysql2/promise")
const db = await mysql.createConnection({ host: "192.168.88.132", port: 3306, user: "xz_feng", password: "Feng123456!", database: "hn_biz_his", supportBigNumbers: true, bigNumberStrings: true, dateStrings: true })
const q = async (s,p)=>{const r=await db.query(s,p);return r[0]}
console.log((await q(`SELECT COLUMN_NAME c FROM information_schema.columns WHERE table_schema='hn_biz_his' AND TABLE_NAME='sys_bed'`)).map(r=>r.c).join(","))
console.log((await q(`SELECT COLUMN_NAME c FROM information_schema.columns WHERE table_schema='hn_biz_his' AND TABLE_NAME='biz_iot_device_bind'`)).map(r=>r.c).join(","))
await db.end()
