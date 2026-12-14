param(
    [Parameter(Mandatory)] [string] $Resources,
    [Parameter(Mandatory)] [string] $Originals
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing
$label = [string][char]0x8054 + [char]0x673A + [char]0x7248

foreach ($folder in Get-ChildItem -LiteralPath $Resources -Directory -Filter 'mipmap-*') {
    foreach ($name in @('app_icon.png', 'ic_launcher_foreground.png')) {
        $target = Join-Path $folder.FullName $name
        if (-not (Test-Path -LiteralPath $target)) { continue }
        $originalFolder = Join-Path $Originals $folder.Name
        $original = Join-Path $originalFolder $name
        if (-not (Test-Path -LiteralPath $original)) {
            New-Item -ItemType Directory -Path $originalFolder -Force | Out-Null
            Copy-Item -LiteralPath $target -Destination $original
        }

        $image = [System.Drawing.Image]::FromFile($original)
        $bitmap = [System.Drawing.Bitmap]::new($image.Width, $image.Height)
        $graphics = [System.Drawing.Graphics]::FromImage($bitmap)
        $background = [System.Drawing.SolidBrush]::new([System.Drawing.Color]::FromArgb(250, 19, 37, 62))
        $adaptive = $name -eq 'ic_launcher_foreground.png'
        $fontSize = $image.Width * $(if ($adaptive) { 0.099 } else { 0.163 })
        $font = [System.Drawing.Font]::new('Microsoft YaHei UI', $fontSize,
            [System.Drawing.FontStyle]::Bold, [System.Drawing.GraphicsUnit]::Pixel)
        $format = [System.Drawing.StringFormat]::new()
        $format.Alignment = [System.Drawing.StringAlignment]::Center
        $format.LineAlignment = [System.Drawing.StringAlignment]::Center
        try {
            $graphics.TextRenderingHint = [System.Drawing.Text.TextRenderingHint]::AntiAliasGridFit
            $graphics.DrawImageUnscaled($image, 0, 0)
            $width = $image.Width * $(if ($adaptive) { 0.37 } else { 0.65 })
            $height = $image.Height * $(if ($adaptive) { 0.15 } else { 0.23 })
            $top = $image.Height * $(if ($adaptive) { 0.565 } else { 0.69 })
            $box = [System.Drawing.RectangleF]::new(($image.Width - $width) / 2, $top, $width, $height)
            $graphics.FillRectangle($background, $box)
            $graphics.DrawString($label, $font, [System.Drawing.Brushes]::White, $box, $format)
            $bitmap.Save($target, [System.Drawing.Imaging.ImageFormat]::Png)
        } finally {
            $format.Dispose()
            $font.Dispose()
            $background.Dispose()
            $graphics.Dispose()
            $bitmap.Dispose()
            $image.Dispose()
        }
    }
}
