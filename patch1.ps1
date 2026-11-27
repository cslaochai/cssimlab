$p = "source\back_end\simlab-biz\src\main\java\com\cs\simlab\biz\journey\MasterDataService.java"
$t = Get-Content -LiteralPath $p -Raw -Encoding UTF8
$t = $t.Replace("fetchSlots(reader, deptId, today);`r`n            byDept.put", "fetchSlots(reader, deptId, deptNames.get(deptId), today);`r`n            byDept.put")
$t = $t.Replace("List<SlotInfo> got = fetchSlots(reader, deptId, today);", "List<SlotInfo> got = fetchSlots(reader, deptId, deptNames.get(deptId), today);")
$t = $t.Replace("byDept.put(deptId, fetchSlots(reader, deptId, today));", "byDept.put(deptId, fetchSlots(reader, deptId, deptNames.get(deptId), today));")
Set-Content -LiteralPath $p -Value $t -Encoding UTF8 -NoNewline
"patched"
