# Runs the real setup.exe on the build machine and checks what it leaves behind.
$ErrorActionPreference = "Stop"
function Check($name, $ok) { if ($ok) { "PASS $name" } else { "FAIL $name"; $script:bad = 1 } }
$setup = Resolve-Path out/setup.exe
"setup.exe is $([math]::Round((Get-Item $setup).Length / 1MB, 1)) MB"

$p = Start-Process $setup "/S /DRIVE=C:\" -Wait -PassThru
Check "C: is refused" ($p.ExitCode -eq 3 -and -not (Test-Path "C:\Matrix Files"))
$p = Start-Process $setup "/S /DRIVE=Z:\" -Wait -PassThru
Check "a drive that isn't there is refused" ($p.ExitCode -eq 3)

if (-not (Test-Path D:\)) { "No second drive on this machine: the rest can't be checked"; exit [int]$bad }
# This machine has no USB drive. A drive the app itself runs from counts too, so run it from D:.
New-Item -ItemType Directory -Force D:\mftemp | Out-Null
$env:TEMP = "D:\mftemp"; $env:TMP = "D:\mftemp"
$dir = "D:\Matrix Files"
$p = Start-Process $setup "/S /DRIVE=D:\" -Wait -PassThru
Check "installs on the chosen drive" ($p.ExitCode -eq 0)
Check "makes login.exe and upload.exe, nothing else" (((Get-ChildItem $dir -Force).Name | Sort-Object) -join "," -eq "login.exe,upload.exe")

$l = Start-Process "$dir\login.exe" -PassThru; Start-Sleep 6
Check "login.exe opens" (-not $l.HasExited)
Check "its window files are on the drive" (Test-Path "D:\.matrix-files\window")
Stop-Process -Id $l.Id -Force; Start-Sleep 2

$u = Start-Process "$dir\upload.exe" -PassThru; Start-Sleep 5
Check "login.exe stays until you've logged in" (Test-Path "$dir\login.exe")
Get-Process login, upload -ErrorAction SilentlyContinue | Stop-Process -Force; Start-Sleep 2

New-Item -ItemType Directory -Force D:\.matrix-files | Out-Null
Set-Content D:\.matrix-files\config.json '{"account":"test@matrix.fun","lock":"x"}'
$l = Start-Process "$dir\login.exe" -PassThru
for ($i = 0; $i -lt 40 -and (Test-Path "$dir\login.exe"); $i++) { Start-Sleep 1 }
Check "logged in: login.exe opened upload.exe and is gone" (-not (Test-Path "$dir\login.exe") -and (Get-Process upload -ErrorAction SilentlyContinue))
Get-Process login, upload -ErrorAction SilentlyContinue | Stop-Process -Force; Start-Sleep 2

$p = Start-Process $setup "/S /DRIVE=D:\" -Wait -PassThru
Check "running setup again keeps the login" ($p.ExitCode -eq 0 -and (Test-Path D:\.matrix-files\config.json) -and -not (Test-Path "$dir\login.exe"))

# Now by hand: click through the windows like a person would.
Remove-Item -Recurse -Force $dir, D:\.matrix-files
Add-Type -AssemblyName System.Windows.Forms, System.Drawing
New-Item -ItemType Directory -Force shots | Out-Null
function Shot($n) {
  $b = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds
  $i = New-Object System.Drawing.Bitmap $b.Width, $b.Height
  [System.Drawing.Graphics]::FromImage($i).CopyFromScreen(0, 0, 0, 0, $i.Size)
  $i.Save((Join-Path (Resolve-Path shots) "$n.png"))
}
$shell = New-Object -ComObject WScript.Shell
$p = Start-Process $setup -PassThru; Start-Sleep 4
foreach ($page in "1-welcome", "2-drive", "3-done") {
  Start-Sleep 3; [void]$shell.AppActivate($p.Id); Start-Sleep 1; Shot $page
  if ($page -ne "3-done") { [System.Windows.Forms.SendKeys]::SendWait("%n"); if ($page -eq "2-drive") { Start-Sleep 1; [System.Windows.Forms.SendKeys]::SendWait("%i") } }
}
Check "clicking through installs it too" ((Test-Path "$dir\login.exe") -and (Test-Path "$dir\upload.exe"))
[void]$shell.AppActivate($p.Id); [System.Windows.Forms.SendKeys]::SendWait("{ENTER}"); Start-Sleep 7; Shot "4-login"
Check "Finish opens login.exe" ([bool](Get-Process login -ErrorAction SilentlyContinue))
Get-Process login, upload, setup -ErrorAction SilentlyContinue | Stop-Process -Force
exit [int]$bad
