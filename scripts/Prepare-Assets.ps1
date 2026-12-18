$ErrorActionPreference = 'Stop'
$npm = if ($IsWindows) { 'npm.cmd' } else { 'npm' }
$root = Split-Path -Parent $PSScriptRoot
$cache = Join-Path $root 'vendor-build'
$source = Join-Path $cache 'readest-engine'
$pin = '4282f94c61c05c292edeec7551f7e1f234c72e15'
$engine = Join-Path $root 'app/src/main/assets/engine'
$converters = Join-Path $root 'app/src/main/assets/converters'

function Invoke-Checked {
    param([scriptblock] $Command)
    & $Command
    if ($LASTEXITCODE -ne 0) { throw "Command exited with code $LASTEXITCODE" }
}

if (!(Test-Path -LiteralPath $source)) {
    New-Item -ItemType Directory -Force -Path $cache | Out-Null
    Invoke-Checked { git clone --filter=blob:none --no-checkout https://github.com/readest/foliate-js.git $source }
    Invoke-Checked { git -C $source checkout --detach $pin }
}
$head = (git -C $source rev-parse HEAD).Trim()
if ($head -ne $pin) { throw "Expected Foliate engine revision $pin, found $head" }
if ((git -C $source diff --name-only -- . ':(exclude)vendor/**')) { throw 'The cached engine source has uncommitted changes.' }

Push-Location $source
try {
    Invoke-Checked { & $npm ci --no-audit --no-fund }
    Invoke-Checked { & $npm run build }
} finally { Pop-Location }

New-Item -ItemType Directory -Force -Path $engine,$converters,(Join-Path $engine 'vendor/pdfjs') | Out-Null
$utf8 = [Text.UTF8Encoding]::new($false)
foreach ($file in Get-ChildItem -LiteralPath $source -File -Filter '*.js') {
    if ($file.Name -in @('eslint.config.js','rollup.config.js','reader.js')) { continue }
    $text = [IO.File]::ReadAllText($file.FullName)
    if ($file.Name -in @('paginator.js','fixed-layout.js')) {
        $text = $text.Replace('allow-same-origin allow-scripts', 'allow-same-origin')
    }
    if ($file.Name -eq 'pdf.js') {
        $text = $text.Replace('/vendor/pdfjs/', '/assets/engine/vendor/pdfjs/').Replace('@pdfjs/pdf.min.mjs', './vendor/pdfjs/pdf.mjs')
        $textLayer = '        createDocument: async () => {'
        if (!$text.Contains($textLayer)) { throw 'Review the PDF text extraction patch for this engine revision.' }
        $text = $text.Replace($textLayer, "        getTextContent: async () => (await getPage(i)).getTextContent(),`n$textLayer")
        $mount = '    canvasElement.replaceChildren(doc.adoptNode(canvas))'
        if (!$text.Contains($mount)) { throw 'Review the PDF bitmap mounting patch for this engine revision.' }
        $text = $text.Replace($mount, @'
    // A canvas adopted into a sandboxed PDF frame can contain pixels but fail
    // to paint on Chromium. Publish the same lossless raster as an image and
    // leave the text and annotation layers in their original coordinates.
    const bitmap = await new Promise(resolve => canvas.toBlob(resolve))
    const image = doc.createElement('img')
    image.style.cssText = canvas.style.cssText
    image.style.display = 'block'
    image.alt = ''
    image.draggable = false
    canvas.width = canvas.height = 0
    if (!bitmap || renderGenerations.get(doc) !== generation || !doc.defaultView) {
        forget()
        return
    }
    const bitmapUrl = URL.createObjectURL(bitmap)
    try {
        image.src = bitmapUrl
        await image.decode()
        if (renderGenerations.get(doc) !== generation || !doc.defaultView) return
        canvasElement.replaceChildren(image)
    } catch {
        forget()
        return
    } finally {
        URL.revokeObjectURL(bitmapUrl)
    }
'@.TrimEnd())
    }
    if ($file.Name -eq 'fixed-layout.js') {
        $text = $text.Replace("'construct-style-sheets-polyfill'", "'./vendor/adoptedStyleSheets.js'")
    }
    [IO.File]::WriteAllText((Join-Path $engine $file.Name), $text, $utf8)
}
Copy-Item -LiteralPath (Join-Path $source 'LICENSE') -Destination (Join-Path $engine 'LICENSE')
Copy-Item -LiteralPath (Join-Path $source 'vendor/zip.js'),(Join-Path $source 'vendor/fflate.js') -Destination (Join-Path $engine 'vendor')
Copy-Item -LiteralPath (Join-Path $source 'node_modules/construct-style-sheets-polyfill/dist/adoptedStyleSheets.js') -Destination (Join-Path $engine 'vendor')
Copy-Item -LiteralPath (Join-Path $source 'node_modules/construct-style-sheets-polyfill/LICENSE.md') -Destination (Join-Path $engine 'vendor/adoptedStyleSheets-LICENSE')
$pdf = Join-Path $source 'node_modules/pdfjs-dist'
$pdfOut = Join-Path $engine 'vendor/pdfjs'
Copy-Item -LiteralPath (Join-Path $pdf 'legacy/build/pdf.mjs'),(Join-Path $pdf 'legacy/build/pdf.worker.min.mjs'),(Join-Path $pdf 'LICENSE') -Destination $pdfOut
$resources = @('cmaps','standard_fonts','wasm','iccs')
foreach ($resource in $resources) {
    $destination = Join-Path $pdfOut $resource
    New-Item -ItemType Directory -Force -Path $destination | Out-Null
    Get-ChildItem -LiteralPath (Join-Path $pdf $resource) | Copy-Item -Destination $destination -Recurse -Force
}
Copy-Item -LiteralPath (Join-Path $source 'vendor/pdfjs/text_layer_builder.css'),(Join-Path $source 'vendor/pdfjs/annotation_layer_builder.css') -Destination $pdfOut
Copy-Item -LiteralPath (Join-Path $source 'node_modules/@zip.js/zip.js/LICENSE') -Destination (Join-Path $engine 'vendor/zip-LICENSE')
Copy-Item -LiteralPath (Join-Path $source 'node_modules/fflate/LICENSE') -Destination (Join-Path $engine 'vendor/fflate-LICENSE')

Push-Location $PSScriptRoot
try {
    Invoke-Checked { & $npm ci --no-audit --no-fund }
    Copy-Item -LiteralPath 'node_modules/mammoth/mammoth.browser.min.js' -Destination (Join-Path $converters 'mammoth.js')
    Copy-Item -LiteralPath 'node_modules/mammoth/LICENSE' -Destination (Join-Path $converters 'mammoth-LICENSE')
    Copy-Item -LiteralPath 'node_modules/markdown-it/dist/browser/markdown-it.umd.min.js' -Destination (Join-Path $converters 'markdown-it.js')
    Copy-Item -LiteralPath 'node_modules/markdown-it/LICENSE' -Destination (Join-Path $converters 'markdown-it-LICENSE')
    $archive = Join-Path $converters 'archive'
    New-Item -ItemType Directory -Force -Path $archive | Out-Null
    Copy-Item -LiteralPath 'node_modules/libarchive.js/dist/libarchive.js','node_modules/libarchive.js/dist/worker-bundle.js','node_modules/libarchive.js/dist/libarchive.wasm','node_modules/libarchive.js/LICENSE' -Destination $archive
} finally { Pop-Location }
