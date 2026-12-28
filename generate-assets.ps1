Add-Type -AssemblyName System.Drawing

$drawableDir = "c:\Users\Paulo\Documents\Project_HomeOSTV\res\drawable"
$assetsDir   = "c:\Users\Paulo\Documents\Project_HomeOSTV\assets"
New-Item -ItemType Directory -Force -Path $drawableDir | Out-Null
New-Item -ItemType Directory -Force -Path $assetsDir | Out-Null

function New-RoundedRectPath([float]$x, [float]$y, [float]$w, [float]$h, [float]$r) {
    $path = New-Object System.Drawing.Drawing2D.GraphicsPath
    $d = $r * 2
    $path.AddArc($x, $y, $d, $d, 180, 90)
    $path.AddArc($x + $w - $d, $y, $d, $d, 270, 90)
    $path.AddArc($x + $w - $d, $y + $h - $d, $d, $d, 0, 90)
    $path.AddArc($x, $y + $h - $d, $d, $d, 90, 90)
    $path.CloseFigure()
    return $path
}

function Draw-FoldedRibbonMark([System.Drawing.Graphics]$g, [float]$ox, [float]$oy, [float]$size, [bool]$drawTile) {
    $s = $size / 120.0
    if ($drawTile) {
        $tileRect = New-Object System.Drawing.RectangleF(($ox + 4*$s), ($oy + 4*$s), (112*$s), (112*$s))
        $tilePath = New-RoundedRectPath ($ox + 4*$s) ($oy + 4*$s) (112*$s) (112*$s) (28*$s)
        $bgBrush = New-Object System.Drawing.Drawing2D.LinearGradientBrush(
            $tileRect,
            [System.Drawing.Color]::FromArgb(255, 12, 23, 21),
            [System.Drawing.Color]::FromArgb(255, 5, 9, 8),
            45.0)
        $rimPen = New-Object System.Drawing.Pen([System.Drawing.Color]::FromArgb(115, 16, 185, 129), [Math]::Max(1.2, 2.0*$s))
        $g.FillPath($bgBrush, $tilePath)
        $g.DrawPath($rimPen, $tilePath)
        $bgBrush.Dispose(); $rimPen.Dispose(); $tilePath.Dispose()
    }

    $whiteBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 248, 250, 252))
    $ribRect = New-Object System.Drawing.RectangleF(($ox + 45*$s), ($oy + 39*$s), (45*$s), (27*$s))
    $ribBrush = New-Object System.Drawing.Drawing2D.LinearGradientBrush(
        $ribRect,
        [System.Drawing.Color]::FromArgb(255, 16, 185, 129),
        [System.Drawing.Color]::FromArgb(255, 20, 184, 166),
        35.0)
    $softBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(145, 16, 185, 129))

    $leftPillar = [System.Drawing.PointF[]]@(
        (New-Object System.Drawing.PointF(($ox + 30*$s), ($oy + 28*$s))),
        (New-Object System.Drawing.PointF(($ox + 45*$s), ($oy + 28*$s))),
        (New-Object System.Drawing.PointF(($ox + 45*$s), ($oy + 92*$s))),
        (New-Object System.Drawing.PointF(($ox + 30*$s), ($oy + 84*$s)))
    )
    $rightPillar = [System.Drawing.PointF[]]@(
        (New-Object System.Drawing.PointF(($ox + 75*$s), ($oy + 36*$s))),
        (New-Object System.Drawing.PointF(($ox + 90*$s), ($oy + 28*$s))),
        (New-Object System.Drawing.PointF(($ox + 90*$s), ($oy + 92*$s))),
        (New-Object System.Drawing.PointF(($ox + 75*$s), ($oy + 92*$s)))
    )
    $crossRibbon = [System.Drawing.PointF[]]@(
        (New-Object System.Drawing.PointF(($ox + 45*$s), ($oy + 51*$s))),
        (New-Object System.Drawing.PointF(($ox + 90*$s), ($oy + 39*$s))),
        (New-Object System.Drawing.PointF(($ox + 90*$s), ($oy + 54*$s))),
        (New-Object System.Drawing.PointF(($ox + 45*$s), ($oy + 66*$s)))
    )
    $leftFold = [System.Drawing.PointF[]]@(
        (New-Object System.Drawing.PointF(($ox + 30*$s), ($oy + 66*$s))),
        (New-Object System.Drawing.PointF(($ox + 45*$s), ($oy + 62*$s))),
        (New-Object System.Drawing.PointF(($ox + 45*$s), ($oy + 74*$s))),
        (New-Object System.Drawing.PointF(($ox + 30*$s), ($oy + 78*$s)))
    )

    $g.FillPolygon($whiteBrush, $leftPillar)
    $g.FillPolygon($whiteBrush, $rightPillar)
    $g.FillPolygon($ribBrush, $crossRibbon)
    $g.FillPolygon($softBrush, $leftFold)

    $whiteBrush.Dispose(); $ribBrush.Dispose(); $softBrush.Dispose()
}

function Render-SquareIcon([int]$px, [string]$outPath, [bool]$transparentOuter) {
    $bmp = New-Object System.Drawing.Bitmap $px, $px
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::HighQuality
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
    if ($transparentOuter) {
        $g.Clear([System.Drawing.Color]::Transparent)
        Draw-FoldedRibbonMark $g 0 0 $px $true
    } else {
        $g.Clear([System.Drawing.Color]::FromArgb(255, 7, 13, 12))
        Draw-FoldedRibbonMark $g 0 0 $px $true
    }
    $bmp.Save($outPath, [System.Drawing.Imaging.ImageFormat]::Png)
    $g.Dispose(); $bmp.Dispose()
}

# 1. 4K Android TV App Icon (1024x1024)
Render-SquareIcon 1024 "$drawableDir\icon.png" $false

# 2. Apple Touch Icon for iPhone/iPad Home Screen (180x180)
Render-SquareIcon 180 "$assetsDir\apple-touch-icon.png" $false

# 3. Standard Multi-Browser favicon.ico (PNG-encoded 32x32 + 64x64 inside ICO container)
$tmp32 = "$assetsDir\_fav32.png"
$tmp64 = "$assetsDir\_fav64.png"
Render-SquareIcon 32 $tmp32 $true
Render-SquareIcon 64 $tmp64 $true
$b32 = [System.IO.File]::ReadAllBytes($tmp32)
$b64 = [System.IO.File]::ReadAllBytes($tmp64)
Remove-Item $tmp32, $tmp64 -Force

$ms = New-Object System.IO.MemoryStream
$bw = New-Object System.IO.BinaryWriter($ms)
# ICONDIR header (6 bytes)
$bw.Write([UInt16]0); $bw.Write([UInt16]1); $bw.Write([UInt16]2)
# Entry 1: 32x32
$off1 = 6 + 16 * 2
$bw.Write([byte]32); $bw.Write([byte]32); $bw.Write([byte]0); $bw.Write([byte]0)
$bw.Write([UInt16]1); $bw.Write([UInt16]32); $bw.Write([UInt32]$b32.Length); $bw.Write([UInt32]$off1)
# Entry 2: 64x64
$off2 = $off1 + $b32.Length
$bw.Write([byte]64); $bw.Write([byte]64); $bw.Write([byte]0); $bw.Write([byte]0)
$bw.Write([UInt16]1); $bw.Write([UInt16]32); $bw.Write([UInt32]$b64.Length); $bw.Write([UInt32]$off2)
# Image payloads
$bw.Write($b32)
$bw.Write($b64)
$bw.Flush()
[System.IO.File]::WriteAllBytes("$assetsDir\favicon.ico", $ms.ToArray())
$bw.Dispose(); $ms.Dispose()

# 4. HD Android TV Leanback Banner (1280x720)
$banner = New-Object System.Drawing.Bitmap 1280, 720
$gb = [System.Drawing.Graphics]::FromImage($banner)
$gb.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::HighQuality
$gb.TextRenderingHint = [System.Drawing.Text.TextRenderingHint]::AntiAliasGridFit
$bRect = New-Object System.Drawing.RectangleF(0, 0, 1280, 720)
$bBg = New-Object System.Drawing.Drawing2D.LinearGradientBrush(
    $bRect,
    [System.Drawing.Color]::FromArgb(255, 11, 20, 18),
    [System.Drawing.Color]::FromArgb(255, 5, 8, 10),
    25.0)
$gb.FillRectangle($bBg, $bRect)
$bBg.Dispose()

$accentBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 16, 185, 129))
$gb.FillRectangle($accentBrush, 0, 0, 1280, 10)

Draw-FoldedRibbonMark $gb 140 205 300 $true

$whiteBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 248, 250, 252))
$mutedBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 148, 163, 158))
$titleFont = New-Object System.Drawing.Font("Segoe UI", 104, [System.Drawing.FontStyle]::Bold)
$subFont = New-Object System.Drawing.Font("Segoe UI", 32, [System.Drawing.FontStyle]::Regular)
$gb.DrawString("Home", $titleFont, $whiteBrush, 485, 222)
$gb.DrawString("OS", $titleFont, $accentBrush, 875, 222)
$gb.DrawString("Living-Room Operating System", $subFont, $mutedBrush, 496, 405)

$banner.Save("$drawableDir\banner.png", [System.Drawing.Imaging.ImageFormat]::Png)
$accentBrush.Dispose(); $whiteBrush.Dispose(); $mutedBrush.Dispose()
$titleFont.Dispose(); $subFont.Dispose(); $gb.Dispose(); $banner.Dispose()
Write-Host "Generated Folded Ribbon H: icon.png (1024x1024), banner.png (1280x720), apple-touch-icon.png (180x180), favicon.ico (32+64)!"
