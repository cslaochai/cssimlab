# 8080 正式后端：复用 IDEA 生成的 classpath，加载当前 target/classes 最新编译产物。
$ErrorActionPreference = "Stop"
$dir = Split-Path -Parent $MyInvocation.MyCommand.Path
$arg = Join-Path $dir "argfile8081.txt"
$out = Join-Path $dir "boot8080.out.log"
$err = Join-Path $dir "boot8080.err.log"
$jp = "D:\tool_jdks\jdk_21\bin\java.exe"

$jvm = @(
  "-Xmx1024m",
  "-Dfile.encoding=UTF-8",
  "-Dsun.stdout.encoding=UTF-8",
  "-Dsun.stderr.encoding=UTF-8"
)
$fileArg = "@$arg"
$app = @(
  "com.his.HisApplication",
  "--server.port=8080",
  "--management.server.port=18080"
)

$all = $jvm + $fileArg + $app
$p = Start-Process -FilePath $jp -ArgumentList $all `
  -RedirectStandardOutput $out -RedirectStandardError $err `
  -NoNewWindow -PassThru
"started PID=$($p.Id)"
