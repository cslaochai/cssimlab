# 8081 只读诊断实例：复用 IDEA 生成的 classpath，加载当前 target/classes 新编译产物。
$ErrorActionPreference = "Stop"
$dir = Split-Path -Parent $MyInvocation.MyCommand.Path
$arg = Join-Path $dir "argfile8081.txt"
$out = Join-Path $dir "boot8081.out.log"
$err = Join-Path $dir "boot8081.err.log"
$jp = "D:\tool_jdks\jdk_21\bin\java.exe"

$jvm = @(
  "-Xmx1024m",
  "-Dfile.encoding=UTF-8",
  "-Dsun.stdout.encoding=UTF-8",
  "-Dsun.stderr.encoding=UTF-8"
)
# @argfile 必须作为单个参数传给 java
$fileArg = "@$arg"
$app = @(
  "com.his.HisApplication",
  "--server.port=8081",
  "--management.server.port=18081",
  "--logging.level.com.his.platform.mapper=DEBUG",
  "--logging.level.com.his.platform.service.impl.SysDepartmentServiceImpl=DEBUG",
  "--logging.level.com.his.platform.service.impl.DeptScopeServiceImpl=DEBUG"
)

$all = $jvm + $fileArg + $app
$p = Start-Process -FilePath $jp -ArgumentList $all `
  -RedirectStandardOutput $out -RedirectStandardError $err `
  -NoNewWindow -PassThru
"started PID=$($p.Id)"
