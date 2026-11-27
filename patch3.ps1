$p = "source\back_end\simlab-biz\src\main\java\com\cs\simlab\biz\journey\FinanceScenarios.java"
$t = Get-Content -LiteralPath $p -Raw -Encoding UTF8
$t = $t.Replace("RoleSession triage = pool.one(""triage"");", "RoleSession registrarRole = pool.registrar();")
$t = $t.Replace("if (cashier == null || triage == null) {", "if (cashier == null || registrarRole == null) {")
$t = $t.Replace('http.post("/appoint/appointUpsert", triage.token()', 'http.post("/appoint/appointUpsert", registrarRole.token()')
Set-Content -LiteralPath $p -Value $t -Encoding UTF8 -NoNewline
"patched finance"
