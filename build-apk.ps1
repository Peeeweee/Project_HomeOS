$ErrorActionPreference = "Stop"

$sdk = "C:\Users\Paulo\AppData\Local\Android\Sdk"
$bt = "$sdk\build-tools\36.1.0"
$platformJar = "$sdk\platforms\android-36\android.jar"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$out = Join-Path $root "build"
$distApk = Join-Path $root "dist\HomeOS-TV-1.0.0.apk"

New-Item -ItemType Directory -Force -Path "$out\res_compiled", "$out\gen", "$out\classes", "$out\dex", (Split-Path -Parent $distApk) | Out-Null

Write-Host "[1/5] Compiling resources with aapt2..."
& "$bt\aapt2.exe" compile --dir "$root\res" -o "$out\res_compiled\res.zip"
& "$bt\aapt2.exe" link `
  -I $platformJar `
  --manifest "$root\AndroidManifest.xml" `
  -A "$root\assets" `
  --java "$out\gen" `
  -o "$out\unaligned.apk" `
  "$out\res_compiled\res.zip"

Write-Host "[2/5] Compiling Java sources..."
$javaFiles = @(Get-ChildItem -Recurse "$root\src" -Filter *.java | ForEach-Object { $_.FullName })
$genFiles = @(Get-ChildItem -Recurse "$out\gen" -Filter *.java -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName })
& javac -source 11 -target 11 -classpath $platformJar -d "$out\classes" ($javaFiles + $genFiles)

Write-Host "[3/5] Converting bytecode to DEX with d8..."
$classFiles = @(Get-ChildItem -Recurse "$out\classes" -Filter *.class | ForEach-Object { $_.FullName })
& "$bt\d8.bat" --min-api 26 --lib $platformJar --output "$out\dex" $classFiles

Write-Host "[4/5] Packaging & aligning APK..."
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$out\unaligned.apk", [System.IO.Compression.ZipArchiveMode]::Update)
$existing = $zip.GetEntry("classes.dex")
if ($existing) { $existing.Delete() }
[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$out\dex\classes.dex", "classes.dex") | Out-Null
$zip.Dispose()

& "$bt\zipalign.exe" -f -p 4 "$out\unaligned.apk" "$out\aligned.apk"

Write-Host "[5/5] Signing APK..."
$keystore = Join-Path $root "homeos-debug.jks"
if (-not (Test-Path $keystore)) {
  & keytool -genkeypair -v -keystore $keystore -storepass homeostv123 -keypass homeostv123 `
    -alias homeostv -keyalg RSA -keysize 2048 -validity 10000 `
    -dname "CN=HomeOS TV, OU=HomeOS, O=HomeOS, L=Davao, ST=PH, C=PH" | Out-Null
}
& "$bt\apksigner.bat" sign --ks $keystore --ks-pass pass:homeostv123 --key-pass pass:homeostv123 `
  --out $distApk "$out\aligned.apk"

Write-Host "SUCCESS! Built signed Android TV APK: $distApk"
