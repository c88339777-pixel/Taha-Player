Add-Type -AssemblyName System.Windows.Forms, System.Drawing
function Shot($name) {
  $b = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds
  $full = New-Object System.Drawing.Bitmap $b.Width, $b.Height
  [System.Drawing.Graphics]::FromImage($full).CopyFromScreen(0, 0, 0, 0, $full.Size)
  $small = New-Object System.Drawing.Bitmap $full, 640, ([int](640 * $b.Height / $b.Width))
  $m = New-Object System.IO.MemoryStream
  $small.Save($m, [System.Drawing.Imaging.ImageFormat]::Jpeg)
  Write-Output "SHOT $name $([Convert]::ToBase64String($m.ToArray()))"
}
function Keys($k, $wait) { [System.Windows.Forms.SendKeys]::SendWait($k); Start-Sleep $wait }
$p = Start-Process out/XylenPlayer.exe -ArgumentList "`"$PWD\test.mp4`"" -PassThru
Start-Sleep 12
(New-Object -ComObject WScript.Shell).AppActivate($p.Id) | Out-Null
Start-Sleep 1
Shot win1
Keys " " 2
Shot win2
Keys "{RIGHT}{RIGHT}{RIGHT}{UP}" 2
Shot win3
Keys " " 1
Keys "f" 4
Shot win4
if ($p.HasExited) { throw "the player closed with code $($p.ExitCode)" }
Stop-Process $p
