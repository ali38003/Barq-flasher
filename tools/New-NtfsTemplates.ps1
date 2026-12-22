#Requires -Version 7.2
param([string]$DiscRoot = "$PSScriptRoot/../../qa-tools/disc",
      [string]$Output = "$PSScriptRoot/../assets/ntfs")
$ErrorActionPreference = 'Stop'
$Output = [IO.Path]::GetFullPath($Output)
[IO.Directory]::CreateDirectory($Output) | Out-Null
foreach ($lib in 'Streams','Core','Ntfs') {
    $dll = Join-Path $DiscRoot "$($lib.ToLowerInvariant())/lib/net5.0/DiscUtils.$lib.dll"
    Add-Type -Path $dll
}
Add-Type -TypeDefinition @'
using System;
using System.IO;
using System.IO.Compression;
public static class BarqNtfs {
    // Only for pristine DiscUtils 0.16.13 volumes with this fixed metadata layout.
    static void NormalizeRecord(byte[] a, int p, int length, long from, long to) {
        int usa = p + BitConverter.ToUInt16(a,p+4);
        if (BitConverter.ToUInt16(a,p+6) != length/512+1) throw new InvalidDataException("USA count");
        for (int i=1; i<=length/512; i++) {
            int end = p + i*512-2;
            if (BitConverter.ToUInt16(a,end) != BitConverter.ToUInt16(a,usa)) throw new InvalidDataException("USA");
            Array.Copy(a,usa+2*i,a,end,2);
        }
        byte[] epoch = BitConverter.GetBytes(132223104000000000L); // 2020-01-01 UTC
        for (int i=p+56; i<=p+length-8; i+=4) {
            long t = BitConverter.ToInt64(a,i);
            if (t>=from && t<=to) Array.Copy(epoch,0,a,i,8);
        }
        for (int i=1; i<=length/512; i++) {
            int end = p + i*512-2;
            Array.Copy(a,end,a,usa+2*i,2);
            Array.Copy(a,usa,a,end,2);
        }
    }
    public static void Normalize(byte[] a, bool populated, long from, long to) {
        if (!BitConverter.IsLittleEndian || a.Length!=134217728 ||
            BitConverter.ToInt64(a,48)!=3280 || BitConverter.ToInt32(a,28)!=2048)
            throw new InvalidDataException("volume geometry");
        byte[] serial = BitConverter.GetBytes(0x4252514e54465331L);
        Array.Copy(serial,0,a,72,8);
        Array.Copy(serial,0,a,a.Length-512+72,8);
        for (int p=0; p<a.Length; p+=1024) {
            uint sig = BitConverter.ToUInt32(a,p);
            if (sig==0x454c4946) NormalizeRecord(a,p,1024,from,to);
            if (sig==0x58444e49) NormalizeRecord(a,p,4096,from,to);
        }
        // $Extend/$ObjId stores the randomly generated IDs in sorted order.
        // Reorder by record number then assign ascending fixed IDs in both copies.
        int index = 3286*4096+336;
        int count = populated?2:1;
        byte[] rows = new byte[88*count];
        for (int i=0; i<count; i++) {
            int p=index+88*i;
            int record=BitConverter.ToUInt16(a,p+16);
            int slot=(record==28?0:record==30?1:-1);
            if (slot<0 || slot>=count) throw new InvalidDataException("ObjId layout");
            int attribute=3287*4096+(slot==0?440:2336);
            for (int j=0;j<16;j++) {
                if (a[p+j]!=a[attribute+j] || a[p+j]!=a[p+40+j]) throw new InvalidDataException("ObjId key");
                a[p+j]=a[p+40+j]=a[attribute+j]=(byte)(slot+1);
            }
            Array.Copy(a,p-16,rows,88*slot,88);
        }
        Array.Copy(rows,0,a,index-16,rows.Length);
    }
    public static string Encode(byte[] a) {
        using (var raw=new MemoryStream()) {
            using (var gz=new GZipStream(raw, CompressionLevel.Optimal,true)) {
                for (int i=0;i<a.Length;i+=4096) {
                    int j=0;
                    while(j<4096 && a[i+j]==0) j++;
                    if(j==4096 && i+4096!=a.Length) continue;
                    byte[] index=BitConverter.GetBytes((uint)(i/4096));
                    gz.Write(index,0,4);
                    gz.Write(a,i,4096);
                }
            }
            return Convert.ToBase64String(raw.ToArray());
        }
    }
}
'@
foreach ($kind in 'empty','wim','esd') {
    $s = [IO.MemoryStream]::new(128MB)
    try {
        $s.SetLength(128MB)
        $from = [DateTime]::UtcNow.AddSeconds(-1).ToFileTimeUtc()
        $n = [DiscUtils.Ntfs.NtfsFileSystem]::Format($s,'BARQ',[DiscUtils.Geometry]::FromCapacity(128MB),2048,262144)
        try {
            if ($kind -ne 'empty') {
                $n.CreateDirectory('sources')
                $f = $n.OpenFile("sources\install.$kind",[IO.FileMode]::Create)
                try { $f.SetLength(8192) } finally { $f.Dispose() }
            }
        } finally { $n.Dispose() }
        [BarqNtfs]::Normalize($s.GetBuffer(),($kind -ne 'empty'),$from,[DateTime]::UtcNow.AddSeconds(1).ToFileTimeUtc())
        $s.Position = 0
        $n = [DiscUtils.Ntfs.NtfsFileSystem]::new($s)
        try {
            if ($n.VolumeLabel -ne 'BARQ' -or $n.ClusterSize -ne 4096) { throw 'Unexpected geometry' }
            $expected = @{'$MFT'=@(3280,8); '$Bitmap'=@(16396,1)}
            if ($kind -ne 'empty') {
                $expected["sources\install.$kind"] = @(4708,2)
                if ($n.GetFileLength("sources\install.$kind") -ne 8192) { throw 'Invalid placeholder' }
            }
            foreach ($path in $expected.Keys) {
                $run = $n.PathToClusters($path)
                if ($run.Length -ne 1 -or $run[0].Offset -ne $expected[$path][0] -or $run[0].Count -ne $expected[$path][1]) {
                    throw "Unexpected allocation for $path"
                }
            }
        } finally { $n.Dispose() }
        $text = [BarqNtfs]::Encode($s.GetBuffer())
        [IO.File]::WriteAllText("$Output/$kind.txt",$text,[Text.Encoding]::ASCII)
        Write-Output "$kind $($text.Length) ASCII bytes"
    } finally { $s.Dispose() }
}
