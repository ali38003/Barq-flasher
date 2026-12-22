package test;

import com.ali.flasher.*;
import java.util.*;
import java.nio.*;
import java.util.zip.CRC32;

/** Sparse drive to test both GPT copies and transition back to MBR. */
public class PartitionTest implements BlockIO {
    final int sector;
    final Map<Long,byte[]> sectors = new HashMap<>();
    PartitionTest(int n) { sector = n; }
    public int blockSize(){return sector;}
    public long totalBlocks(){return 300000;}
    public void close(){}
    public String displayName(){return "partition fixture";}
    public void sync(){}
    public void write(long l,byte[] data,int off,int n){
        if(l<0 || n%sector!=0 || l+n/sector>totalBlocks()) throw new AssertionError("bad LBA");
        for(int i=0;i<n;i+=sector) sectors.put(l++,Arrays.copyOfRange(data,off+i,off+i+sector));
    }
    public void read(long l,byte[] data,int off,int n){
        for(int i=0;i<n;i+=sector)System.arraycopy(sectors.get(l++),0,data,off+i,sector);
    }
    static void check(boolean ok,String reason){if(!ok)throw new AssertionError(reason);}
    byte[] header(long l){
        byte[] data=sectors.get(l).clone();
        ByteBuffer b=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int sum=b.getInt(16);
        b.putInt(16,0);
        CRC32 crc=new CRC32();
        crc.update(data,0,92);
        check((int)crc.getValue()==sum && b.getLong(24)==l && b.getLong(32)==totalBlocks()-l,"header CRC or address");
        byte[] entries=new byte[16384];
        read(b.getLong(72),entries,0,entries.length);
        crc.reset();crc.update(entries);
        check((int)crc.getValue()==b.getInt(88),"entry CRC");
        return Arrays.copyOfRange(data,56,72);
    }
    void format(boolean dual,boolean gpt)throws Exception {
        if(dual)Fat32.writeTwoPartitionTable(this,gpt,12,"BOOT","DATA",80000);
        else Fat32.writePartitionTable(this,gpt,12,"BOOT");
    }
    public static void main(String[] args)throws Exception{
        for(int n:new int[]{512,4096})for(boolean dual:new boolean[]{true,false}){
            PartitionTest disk=new PartitionTest(n);
            disk.format(dual,true);
            byte[] guid=disk.header(1);
            check(Arrays.equals(guid,disk.header(disk.totalBlocks()-1)),"mismatched GPT disk identifiers");
            disk.format(dual,false);
            for(long l:new long[]{1,disk.totalBlocks()-1})
                check(Arrays.equals(new byte[n],disk.sectors.get(l)),"stale GPT after MBR format");
        }
        System.out.println("PASS GPT identity, primary and backup CRCs, GPT to MBR conversion");
    }
}
