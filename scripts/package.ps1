<#
.SYNOPSIS
  Đóng gói Bootdeck thành thư mục chạy độc lập (không cần cài Java): dist\bootdeck\bootdeck.exe

.DESCRIPTION
  1. Build bằng Maven wrapper (kèm chạy test, trừ khi -SkipTests).
  2. jlink một runtime chỉ gồm 4 module cần thiết.
  3. jpackage tạo app-image (launcher .exe dạng console).
  4. Chạy thử một lượt để ghi AOT cache (Java 25) rồi bật nó trong launcher: khởi động nhanh hơn.
  Cần JDK 25 (lấy từ JAVA_HOME của người dùng).
#>
param([switch]$SkipTests)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

if (-not $env:JAVA_HOME) { $env:JAVA_HOME = [Environment]::GetEnvironmentVariable('JAVA_HOME', 'User') }
$jdk = $env:JAVA_HOME
foreach ($tool in 'java', 'jlink', 'jpackage') {
    if (-not (Test-Path "$jdk\bin\$tool.exe")) { throw "Không thấy $tool trong $jdk\bin. Cần JDK 25." }
}

Write-Host '1/4 Build...'
$mvnArgs = @('-B', '-q', 'package')
if ($SkipTests) { $mvnArgs += '-DskipTests' }
& .\mvnw.cmd @mvnArgs
if ($LASTEXITCODE -ne 0) { throw 'Build thất bại' }

$work = Join-Path $root 'target\package'
$dist = Join-Path $root 'dist'
Remove-Item $work, "$dist\bootdeck" -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force "$work\input", $dist | Out-Null
Copy-Item 'bootdeck-cli\target\bootdeck.jar' "$work\input\"

Write-Host '2/4 jlink runtime...'
& "$jdk\bin\jlink.exe" --add-modules 'java.base,java.xml,java.net.http,jdk.httpserver,jdk.attach,jdk.management,java.management.rmi' `
    --strip-debug --no-header-files --no-man-pages --compress zip-6 --output "$work\runtime"
if ($LASTEXITCODE -ne 0) { throw 'jlink thất bại' }

Write-Host '3/4 jpackage app-image...'
$version = ([xml](Get-Content pom.xml)).project.version -replace '-SNAPSHOT', ''
$javaOptions = @('-XX:+UseSerialGC', '-XX:TieredStopAtLevel=1', '-Xss512k', '-Xms16m', '-Xmx256m', '-XX:ReservedCodeCacheSize=32m',
    '--enable-native-access=ALL-UNNAMED', '-XX:AOTCache=$APPDIR\bootdeck.aot', '-Xlog:aot=off', '-Xlog:cds=off')
$jpArgs = @('--type', 'app-image', '--name', 'bootdeck', '--app-version', $version, '--vendor', 'Bootdeck',
    '--input', "$work\input", '--main-jar', 'bootdeck.jar', '--main-class', 'dev.bootdeck.cli.Main',
    '--runtime-image', "$work\runtime", '--dest', $dist, '--win-console')
foreach ($o in $javaOptions) { $jpArgs += @('--java-options', $o) }
& "$jdk\bin\jpackage.exe" @jpArgs
if ($LASTEXITCODE -ne 0) { throw 'jpackage thất bại' }

Write-Host '4/4 Ghi AOT cache...'
$app = "$dist\bootdeck"
$java = "$app\runtime\bin\java.exe"
# Lượt chạy huấn luyện: quét chính thư mục nguồn này, nạp gần như mọi lớp của lệnh check và máy chủ web.
# JVM in thông báo "Picked up JAVA_TOOL_OPTIONS" ra stderr khi tạo cache: không phải lỗi.
$ErrorActionPreference = 'Continue'
# Cài đặt và log của lượt huấn luyện ghi vào thư mục tạm, không lẫn vào dữ liệu thật trong %LOCALAPPDATA%\Bootdeck.
$trainData = Join-Path ([IO.Path]::GetTempPath()) ("bootdeck-train-" + [Guid]::NewGuid().ToString('N'))
# Cờ phải khớp với launcher (đặc biệt --enable-native-access và GC), nếu không JVM sẽ bỏ qua cache.
& $java -XX:AOTCacheOutput="$app\app\bootdeck.aot" -Xlog:aot=off -Xlog:cds=off --enable-native-access=ALL-UNNAMED `
    -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xss512k -Xms16m -Xmx256m -XX:ReservedCodeCacheSize=32m `
    "-Dbootdeck.data=$trainData" -cp "$app\app\bootdeck.jar" dev.bootdeck.cli.Main train $root 2>&1 | Out-Null
Remove-Item -Recurse -Force $trainData -ErrorAction SilentlyContinue
$ErrorActionPreference = 'Stop'
if (-not (Test-Path "$app\app\bootdeck.aot")) { Write-Warning 'Không tạo được AOT cache; ứng dụng vẫn chạy được, chỉ khởi động chậm hơn.' }

$size = (Get-ChildItem $app -Recurse -File | Measure-Object Length -Sum).Sum / 1MB
Write-Host ("Xong: {0}\bootdeck.exe ({1:N1} MB)" -f $app, $size)
