import io

edits = [
 (r"E:\work_source\his_cslk\cssimlab\source\back_end\simlab-web\src\main\java\com\cs\simlab\web\JourneyService.java",
  'master.refreshSlots(pool.one("admin"), pool.one("scheduler"), pool.one("outpatient"));',
  'master.refreshSlots(pool.one("admin"), pool.one("scheduler"), pool.one("outpatient"), pool.registrar());'),
 (r"E:\work_source\his_cslk\cssimlab\source\back_end\simlab-biz\src\main\java\com\cs\simlab\biz\journey\EdgeScenarios.java",
  'this.master.growCapacityNow(this.pool.one("scheduler"), this.pool.one("outpatient"));',
  'this.master.growCapacityNow(this.pool.one("scheduler"), this.pool.one("outpatient"), this.pool.registrar());'),
 (r"E:\work_source\his_cslk\cssimlab\source\back_end\simlab-biz\src\main\java\com\cs\simlab\biz\journey\JourneyRunner.java",
  'master.growCapacity(pool.one("scheduler"), pool.one("outpatient"));',
  'master.growCapacity(pool.one("scheduler"), pool.one("outpatient"), registrar);'),
]

for p, old, new in edits:
    t = io.open(p, encoding="utf-8").read()
    n = t.count(old)
    t = t.replace(old, new)
    io.open(p, "w", encoding="utf-8", newline="\n").write(t)
    print("patched", p, n)
