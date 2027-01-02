# 血液净化铺底工具

给「已确诊慢性肾脏病、还没建透析档案」的住院患者建血透档案并开第一张处方，
让 cssimlab 的血透巡检（`DialysisWatch` → `DialysisSimService`）有单可跑。

口径：
- 读：直连 HIS 库（`hn_biz_his`）只读，候选人从 `biz_inpatient_diagnosis` 按诊断挑，已建过档案的任何状态都跳过。
- 写：只走 HIS 真实接口 `/medicaltech/dialysis/archive/upsert`、`/prescription/upsert`、`/machine/upsert`，
  用医技岗位账号（`mayujuan`，角色 10017，持 `medtech:dialysis:add/edit`）登录，不在库里直接 INSERT。
- 不排班：排班 / 上机 / 下机由巡检按节拍自己推进（`POST /api/sim/ticks/dialysis/run` 可手动催一轮）。

## 运行

```powershell
$be="E:\work_source\his_cslk\cssimlab\source\back_end"; $m2="$env:USERPROFILE\.m2\repository"
$cp=@(
  "$be\simlab-biz\target\classes","$be\simlab-common\target\classes",
  "$m2\com\fasterxml\jackson\core\jackson-databind\2.15.4\jackson-databind-2.15.4.jar",
  "$m2\com\fasterxml\jackson\core\jackson-core\2.15.4\jackson-core-2.15.4.jar",
  "$m2\com\fasterxml\jackson\core\jackson-annotations\2.15.4\jackson-annotations-2.15.4.jar",
  "$m2\org\bouncycastle\bcprov-jdk18on\1.78.1\bcprov-jdk18on-1.78.1.jar",
  "$m2\org\slf4j\slf4j-api\2.0.13\slf4j-api-2.0.13.jar",
  "$m2\com\mysql\mysql-connector-j\8.4.0\mysql-connector-j-8.4.0.jar"
) -join ";"
cd E:\work_source\his_cslk\cssimlab\tools\dialysis-seed
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp $cp DialysisSeeder.java 6 --dry-run   # 只看候选人
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp $cp DialysisSeeder.java 6              # 建档 + 开方
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp $cp DialysisSeeder.java --stop-machine=DPFX-M1
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp $cp DialysisBoard.java                 # 看板/台账/工作量只读自检
```

参数：第一个数字是本次最多建几个档案（默认 6）；`--dry-run` 只列候选不写；`--stop-machine=机位号` 把机位停用（状态 3，不删行）。

## 注意

- 一人一档：同一患者已有档案（在透/暂停/退出）时不会再建。
- 建档原因按患者住院诊断里的糖尿病/高血压/多囊肾挑原发病，其余按慢性肾小球肾炎，并写明 eGFR 与进入透析指征。
- 机位下拉按 `machine_no` 升序出（`selectUsable`），巡检取第一个空机位，所以测试机位要先停用，否则单子会排到测试机上。
