$p = "source\back_end\simlab-biz\src\main\java\com\cs\simlab\biz\journey\ScheduleSeeder.java"
$t = Get-Content -LiteralPath $p -Raw -Encoding UTF8
$t = $t.Replace("public synchronized boolean topUpSource(RoleSession scheduler, LocalDate date) {", "public synchronized boolean topUpSource(RoleSession scheduler, RoleSession reader, LocalDate date) {")
$t = $t.Replace("long id = findScheduleId(scheduler, p.deptId(), date, p.doctorId());", "long id = findScheduleId(reader, p.deptId(), date, p.doctorId());")
$t = $t.Replace("public synchronized void ensureTodaySchedule(RoleSession scheduler, RoleSession outpatient, LocalDate date) {", "public synchronized void ensureTodaySchedule(RoleSession scheduler, RoleSession outpatient, RoleSession reader, LocalDate date) {")
$t = $t.Replace("if (seedOne(scheduler, outpatient, date, p)) {", "if (seedOne(scheduler, outpatient, reader, date, p)) {")
$t = $t.Replace("public synchronized void ensureTodaySchedule(RoleSession scheduler, RoleSession outpatient,`r`n                                                 LocalDate date, long deptId) {", "public synchronized void ensureTodaySchedule(RoleSession scheduler, RoleSession outpatient, RoleSession reader,`r`n                                                 LocalDate date, long deptId) {")
$t = $t.Replace("if (p.deptId() == deptId && seedOne(scheduler, outpatient, date, p)) {", "if (p.deptId() == deptId && seedOne(scheduler, outpatient, reader, date, p)) {")
$t = $t.Replace("private boolean seedOne(RoleSession scheduler, RoleSession outpatient, LocalDate date, Plan p) {`r`n        long existing = findScheduleId(scheduler, p.deptId(), date, p.doctorId());", "private boolean seedOne(RoleSession scheduler, RoleSession outpatient, RoleSession reader, LocalDate date, Plan p) {`r`n        long existing = findScheduleId(reader, p.deptId(), date, p.doctorId());")
$t = $t.Replace("        long id = findScheduleId(scheduler, p.deptId(), date, p.doctorId());`r`n        if (id <= 0) {", "        long id = findScheduleId(reader, p.deptId(), date, p.doctorId());`r`n        if (id <= 0) {")
Set-Content -LiteralPath $p -Value $t -Encoding UTF8 -NoNewline
"ok"
