# Rebuilding the NTFS templates

Run from the repository root on Windows with PowerShell 7.2 or newer. The tested build uses PowerShell 7.6.9 and .NET 10.0.14. The generator formats only an in-memory stream. Never pass it an existing volume. The normalization offsets are specific to the pinned DiscUtils release and pristine template layout.

Use a local directory outside the repository for extracted NuGet packages. If the packages are already extracted, skip the download and set $root to that directory.

```powershell
$ErrorActionPreference = 'Stop'
$root = Join-Path ([IO.Path]::GetTempPath()) ('barq-disc-' + [guid]::NewGuid())
New-Item -ItemType Directory -Path $root | Out-Null
$hashes = @{
    core = '10C97C55CD6704E88F1B48A51CBC1AAFF507D8916E98F119D67B2DD38F5EB7E0'
    ntfs = 'BF02826334CF8564B5BA7D7B34028E335D065295250636ADFACA714EF2211430'
    streams = '0D27AD1C0E7A33F18B83471784C8CB264F063D16B94C089E69749B396ADF9F0F'
}
foreach ($lib in $hashes.Keys) {
    $id = "discutils.$lib"
    $uri = "https://api.nuget.org/v3-flatcontainer/$id/0.16.13/$id.0.16.13.nupkg"
    Invoke-WebRequest $uri -OutFile "$root/$lib.zip"
    if ((Get-FileHash "$root/$lib.zip").Hash -ne $hashes[$lib]) { throw "Checksum mismatch for $id" }
    Expand-Archive "$root/$lib.zip" "$root/$lib"
}
./tools/New-NtfsTemplates.ps1 -DiscRoot $root -Output "$root/rebuilt"
Compare-Object (Get-FileHash assets/ntfs/*.txt).Hash (Get-FileHash "$root/rebuilt/*.txt").Hash
```

No comparison output means matching hashes. Different .NET versions may compress the same bytes differently. To regenerate the checked-in assets, omit the -Output argument.

Each text file contains a single ASCII Base64 string without BOM or newline. Decompress the decoded bytes with gzip. Read a little-endian unsigned 32-bit cluster number followed by 4096 bytes, repeating until EOF. The final record covers the backup boot sector. Missing clusters represent zeros. Restore into a zero-filled 128 MiB volume.

Each volume uses 512-byte sectors, 2048 hidden sectors, the label BARQ, and 4096-byte clusters. The generator checks the master file table at cluster 3280 (8 clusters), the allocation bitmap at 16396 (one cluster), and placeholders at 4708 (two clusters). The empty template omits the sources directory. The other two templates contain an 8192-byte placeholder named sources/install.wim or sources/install.esd. The generator normalizes metadata timestamps, volume serials and object IDs for reproducible builds.

## Attribution

[DiscUtils](https://github.com/DiscUtils/DiscUtils/tree/59d7cadab839c6d8dfcf52f8be5efe6d2ced190f) by Kenneth Bell and contributors. The build uses DiscUtils.Core, DiscUtils.Streams and DiscUtils.Ntfs 0.16.13. No DiscUtils binaries are bundled in these assets.

[MIT license](https://github.com/DiscUtils/DiscUtils/blob/59d7cadab839c6d8dfcf52f8be5efe6d2ced190f/LICENSE.txt)

```text
Copyright (c) 2008-2011, Kenneth Bell
Copyright (c) 2014, Quamotion

Permission is hereby granted, free of charge, to any person obtaining a
copy of this software and associated documentation files (the "Software"),
to deal in the Software without restriction, including without limitation
the rights to use, copy, modify, merge, publish, distribute, sublicense,
and/or sell copies of the Software, and to permit persons to whom the
Software is furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER
DEALINGS IN THE SOFTWARE.
```
