Add-Type -AssemblyName System.Drawing

$drawableDir = "c:\Users\Paulo\Documents\Project_HomeOSTV\res\drawable"
New-Item -ItemType Directory -Force -Path $drawableDir | Out-Null

# 1. 4K-Ready App Icon (1024x1024) - Crisp HomeOS architectural emblem
$icon = New-Object System.Drawing.Bitmap 1024, 1024
$g = [System.Drawing.Graphics]::FromImage($icon)
$g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::HighQuality
$g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
$g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
$g.Clear([System.Drawing.Color]::FromArgb(255, 8, 11, 10))

$accentBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 16, 185, 129))
$softBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(42, 16, 185, 129))
$accentPen = New-Object System.Drawing.Pen([System.Drawing.Color]::FromArgb(255, 16, 185, 129), 34)
$whitePen = New-Object System.Drawing.Pen([System.Drawing.Color]::FromArgb(255, 244, 247, 246), 44)
$whitePen.StartCap = [System.Drawing.Drawing2D.LineCap]::Round
$whitePen.EndCap = [System.Drawing.Drawing2D.LineCap]::Round
$whitePen.LineJoin = [System.Drawing.Drawing2D.LineJoin]::Round

# Outer emblem frame
$g.FillRectangle($softBrush, 160, 160, 704, 704)
$g.DrawRectangle($accentPen, 160, 160, 704, 704)

# HomeOS architectural roof & pillars + emerald core
$pts = [System.Drawing.Point[]]@(
    (New-Object System.Drawing.Point(330, 690)),
    (New-Object System.Drawing.Point(330, 440)),
    (New-Object System.Drawing.Point(512, 310)),
    (New-Object System.Drawing.Point(694, 440)),
    (New-Object System.Drawing.Point(694, 690))
)
$g.DrawLines($whitePen, $pts)
$g.FillEllipse($accentBrush, 464, 540, 96, 96)

$icon.Save("$drawableDir\icon.png", [System.Drawing.Imaging.ImageFormat]::Png)
$g.Dispose(); $icon.Dispose()

# 2. HD Android TV Leanback Banner (1280x720 - 4x sharper than 320x180!)
$banner = New-Object System.Drawing.Bitmap 1280, 720
$gb = [System.Drawing.Graphics]::FromImage($banner)
$gb.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::HighQuality
$gb.TextRenderingHint = [System.Drawing.Text.TextRenderingHint]::AntiAliasGridFit
$gb.Clear([System.Drawing.Color]::FromArgb(255, 8, 11, 10))

$gb.FillRectangle($accentBrush, 0, 0, 1280, 14)

$bPen = New-Object System.Drawing.Pen([System.Drawing.Color]::FromArgb(255, 16, 185, 129), 14)
$wPen = New-Object System.Drawing.Pen([System.Drawing.Color]::FromArgb(255, 244, 247, 246), 18)
$wPen.StartCap = [System.Drawing.Drawing2D.LineCap]::Round
$wPen.EndCap = [System.Drawing.Drawing2D.LineCap]::Round
$wPen.LineJoin = [System.Drawing.Drawing2D.LineJoin]::Round

$gb.FillRectangle($softBrush, 140, 210, 260, 260)
$gb.DrawRectangle($bPen, 140, 210, 260, 260)
$bPts = [System.Drawing.Point[]]@(
    (New-Object System.Drawing.Point(205, 405)),
    (New-Object System.Drawing.Point(205, 312)),
    (New-Object System.Drawing.Point(270, 265)),
    (New-Object System.Drawing.Point(335, 312)),
    (New-Object System.Drawing.Point(335, 405))
)
$gb.DrawLines($wPen, $bPts)
$gb.FillEllipse($accentBrush, 250, 348, 40, 40)

$whiteBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 244, 247, 246))
$mutedBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 142, 155, 150))
$titleFont = New-Object System.Drawing.Font("Segoe UI", 104, [System.Drawing.FontStyle]::Bold)
$subFont = New-Object System.Drawing.Font("Segoe UI", 34, [System.Drawing.FontStyle]::Regular)
$gb.DrawString("Home", $titleFont, $whiteBrush, 455, 215)
$gb.DrawString("OS", $titleFont, $accentBrush, 845, 215)
$gb.DrawString("Living-Room Operating System", $subFont, $mutedBrush, 466, 398)

$banner.Save("$drawableDir\banner.png", [System.Drawing.Imaging.ImageFormat]::Png)
$gb.Dispose(); $banner.Dispose()
Write-Host "Generated 1024x1024 icon.png and 1280x720 HD banner.png!"
