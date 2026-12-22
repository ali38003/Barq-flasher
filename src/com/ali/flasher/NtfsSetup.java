package com.ali.flasher;

import java.io.*;
import java.util.*;

/** FAT32 EFI/Setup plus NTFS install media. No firmware NTFS driver is required. */
final class NtfsSetup {
    static boolean payload(String path) {
        return "sources/install.wim".equalsIgnoreCase(path) ||
                "sources/install.esd".equalsIgnoreCase(path);
    }
    private static void check(BlockIO io, FlashEngine.Options opt, Progress p) throws IOException {
        if (p!=null && p.isCancelled()) throw new IOException("cancelled");
        if (io.blockSize()!=512 || io.totalBlocks()>0xffffffffL || opt.persistenceBytes!=0)
            throw new IOException("NTFS requires 512-byte sectors, <=2 TiB and no persistence");
    }
    static void format(BlockIO io, FlashEngine.Options opt, Progress p) throws Exception {
        check(io,opt,p);
        long sectors=io.totalBlocks()-Fat32.PART_START-(opt.gpt?33:0);
        NtfsVolume data=new NtfsVolume(opt.assets,Fat32.PART_START,sectors,null);
        check(io,opt,p);
        if(!opt.quickFormat)FlashEngine.zeroWholeDrive(io,p);
        check(io,opt,p);
        Fat32.writePartitionTable(io,opt.gpt,7,"BARQ");
        data.write(io,null,p,true);
    }

    static void install(BlockIO io, BlockIO probe, Iso9660.Source src, List<Iso9660.Entry> entries,
                        FlashEngine.Options opt, Progress p) throws Exception {
        check(io,opt,p);
        Iso9660.Entry image=null;
        long bootBytes=0;
        boolean setup=false;
        for(Iso9660.Entry e:entries) {
            if(e.dir)continue;
            if(payload(e.path)) {
                if(image!=null)throw new IOException("Ambiguous Windows install image");
                image=e;
            } else {
                if(e.size>0xffffffffL)throw new IOException("Oversize FAT32 boot file: "+e.path);
                if(e.path.equalsIgnoreCase("sources/boot.wim") && e.size>0)setup=true;
                bootBytes+=e.size;
            }
        }
        if(image==null || !setup)throw new IOException("Missing Windows boot.wim or install.wim/ESD");
        long end=io.totalBlocks()-(opt.gpt?33:0);
        long split=Fat32.PART_START+Math.max(524288L,((bootBytes+(128L<<20)+1048575)>>20)*2048);
        long sectors=end-split;
        NtfsVolume data=new NtfsVolume(opt.assets,split,sectors,image);
        Progress scan=p==null?null:new Progress() {
            public void onProgress(String phase,long done,long total){p.onProgress("hash",done,total);}
            public boolean isCancelled(){return p.isCancelled();}
        };
        boot(probe,src,entries,opt,scan,sectors,bootBytes,null);
        data.write(probe,src,scan,false);
        check(io,opt,p);
        if(io.totalBlocks()!=probe.totalBlocks())throw new IOException("drive changed");
        if(!opt.quickFormat)FlashEngine.zeroWholeDrive(io,p);
        check(io,opt,p);
        IsoVerifier verifier=opt.verify?new IsoVerifier():null;
        boot(io,src,entries,opt,p,sectors,bootBytes,verifier);
        data.write(io,src,p,opt.verify);
        if(verifier!=null)verifier.verify(io,false,p);
    }

    private static void boot(BlockIO io,Iso9660.Source src,List<Iso9660.Entry> entries,
            FlashEngine.Options opt,Progress p,long sectors,long total,IsoVerifier verifier)throws Exception{
        long[] parts=Fat32.writeTwoPartitionTable(io,opt.gpt,12,opt.label,"BARQ",sectors,true);
        Fat32.Writer writer=new Fat32.Writer(io,Fat32.formatAt(io,parts[0],parts[1],opt.label,0,null));
        long[] done={0};
        for(Iso9660.Entry e:entries){
            if(p!=null && p.isCancelled())throw new IOException("cancelled");
            if(payload(e.path))continue;
            if(e.dir){writer.ensureDir(e.path);continue;}
            InputStream in=Iso9660.openEntry(src,e);
            try{
                if(verifier!=null)in=verifier.track(e.path,e.size,in);
                writer.addFile(e.path,e.size,in,p,done,total);
            } finally {in.close();}
        }
        writer.finish();
        io.sync();
    }
}
