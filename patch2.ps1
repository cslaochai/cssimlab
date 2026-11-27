$p = "source\back_end\simlab-biz\src\main\java\com\cs\simlab\biz\journey\EdgeScenarios.java"
$t = Get-Content -LiteralPath $p -Raw -Encoding UTF8
$t = $t.Replace("        RoleSession cashier;`r`n        RoleSession triage;", "        RoleSession cashier;`r`n        RoleSession registrar;`r`n        RoleSession triage;")
$t = $t.Replace("        c.triage = this.pool.one(""triage"");", "        c.registrar = this.pool.registrar();`r`n        c.triage = this.pool.triageFor(slot.deptId());")
$t = $t.Replace('this.http.post("/appoint/appointUpsert", c.triage.token()', 'this.http.post("/appoint/appointUpsert", c.registrar.token()')
$t = $t.Replace('this.http.post("/appoint/cancelRegist", c.triage.token()', 'this.http.post("/appoint/cancelRegist", c.registrar.token()')
Set-Content -LiteralPath $p -Value $t -Encoding UTF8 -NoNewline
"patched"
