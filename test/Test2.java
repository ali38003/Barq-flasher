package test;

import com.ali.flasher.*;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

public class Test2 {
    static Progress prog = new Progress() {
        public void onProgress(String p, long d, long t) {}
        public boolean isCancelled() { return false; }
    };

    static void check(boolean c, String m) {
        System.out.println((c ? "PASS " : "FAIL ") + m);
        if (!c) System.exit(1);
    }

    static File makeIso(String dir, String name, int seed, int mb) throws Exception {
        File f = new File(dir, name);
        byte[] buf = new byte[1024 * 1024];
        Random r = new Random(seed);
        OutputStream out = new FileOutputStream(f);
        for (int i = 0; i < mb; i++) { r.nextBytes(buf); out.write(buf); }
        out.close();
        return f;
    }

    static MultiEngine.Item item(File f, long persistBytes) {
        MultiEngine.Item it = new MultiEngine.Item();
        it.src = Test.fileSource(f);
        it.fileName = f.getName();
        it.fileSize = f.length();
        it.persistenceBytes = persistBytes;
        return it;
    }

    static String shaFile(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        InputStream in = new FileInputStream(f);
        byte[] buf = new byte[1 << 20];
        int r;
        while ((r = in.read(buf)) > 0) md.update(buf, 0, r);
        in.close();
        StringBuilder sb = new StringBuilder();
        for (byte v : md.digest()) sb.append(String.format("%02x", v));
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        String dir = args[0];
        String proj = ".";
        File ubuntu = makeIso(dir, "ubuntu-24.iso", 11, 40);
        File kodachi = makeIso(dir, "kodachi.iso", 22, 30);
        File kali = makeIso(dir, "kali-linux.iso", 33, 25);
        File debian = makeIso(dir, "debian.iso", 44, 20);
        String shaUbuntu = shaFile(ubuntu), shaKodachi = shaFile(kodachi);
        String shaKali = shaFile(kali);
        Files.write(Paths.get(dir + "/sha-ubuntu.txt"), shaUbuntu.getBytes());
        Files.write(Paths.get(dir + "/sha-kodachi.txt"), shaKodachi.getBytes());
        Files.write(Paths.get(dir + "/sha-kali.txt"), shaKali.getBytes());

        // 1) Create multi-boot drive with 2 systems + persistence
        Test.FileBlockIO io = new Test.FileBlockIO(dir + "/ventoy.img",
                2L * 1024 * 1024 * 1024);
        MultiEngine.BootAssets assets = new MultiEngine.BootAssets();
        assets.bootImg = Files.readAllBytes(Paths.get(proj + "/assets/ventoy/boot.img"));
        assets.coreImgXz = new FileInputStream(proj + "/assets/ventoy/core.img.xz");
        assets.ventoyDiskImgXz = new FileInputStream(proj + "/assets/ventoy/ventoy.disk.img.xz");
        List<MultiEngine.Item> items = new ArrayList<MultiEngine.Item>();
        items.add(item(ubuntu, 256L * 1024 * 1024));
        items.add(item(kodachi, 128L * 1024 * 1024));
        MultiEngine.flashMulti(io, items, assets, prog);
        System.out.println("multi created");

        // 2) Probe existing
        VentoyAdd.Existing ex = VentoyAdd.probe(io);
        check(ex.isVentoy, "probe detects Ventoy");
        check(ex.images.size() == 2 && ex.images.contains("ubuntu-24.iso")
                && ex.images.contains("kodachi.iso"), "probe lists 2 images: " + ex.images);
        check(ex.backends.size() == 2, "probe lists 2 backends: " + ex.backends);
        check(ex.ventoyJson != null && ex.ventoyJson.contains("ubuntu-24"),
                "probe reads ventoy.json");
        long freeBefore = ex.freeBytes;
        System.out.println("free before add: " + freeBefore / 1048576 + " MiB");

        // 3) Add a third system + persistence WITHOUT erasing
        List<MultiEngine.Item> add = new ArrayList<MultiEngine.Item>();
        add.add(item(kali, 128L * 1024 * 1024));
        VentoyAdd.addSystems(io, add, prog);
        ex = VentoyAdd.probe(io);
        check(ex.images.size() == 3 && ex.images.contains("kali-linux.iso"),
                "after add: 3 images " + ex.images);
        check(ex.backends.size() == 3, "after add: 3 backends " + ex.backends);
        check(ex.ventoyJson.contains("ubuntu-24") && ex.ventoyJson.contains("kodachi")
                && ex.ventoyJson.contains("kali-linux"),
                "json merged all 3: " + ex.ventoyJson);
        check(ex.freeBytes < freeBefore, "free space decreased");

        // 4) Add many more (unlimited count) small systems
        List<MultiEngine.Item> many = new ArrayList<MultiEngine.Item>();
        for (int i = 0; i < 15; i++) {
            File f = makeIso(dir, "tool-" + i + ".iso", 100 + i, 2);
            many.add(item(f, 0));
        }
        VentoyAdd.addSystems(io, many, prog);
        ex = VentoyAdd.probe(io);
        check(ex.images.size() == 18, "18 images total: " + ex.images.size());

        // 5) Delete one existing system
        VentoyAdd.deleteSystem(io, "kodachi.iso", prog);
        ex = VentoyAdd.probe(io);
        check(ex.images.size() == 17 && !ex.images.contains("kodachi.iso"),
                "kodachi deleted, 17 left");
        check(!ex.backends.contains("kodachi.dat"), "kodachi backend deleted");
        check(!ex.ventoyJson.contains("kodachi"), "json entry removed");
        check(ex.ventoyJson.contains("ubuntu-24") && ex.ventoyJson.contains("kali"),
                "other json entries kept");

        // 6) Add after delete (reuse freed space / deleted slots)
        List<MultiEngine.Item> add2 = new ArrayList<MultiEngine.Item>();
        add2.add(item(debian, 64L * 1024 * 1024));
        VentoyAdd.addSystems(io, add2, prog);
        ex = VentoyAdd.probe(io);
        check(ex.images.contains("debian.iso") && ex.images.size() == 18,
                "debian added after delete: " + ex.images.size());
        io.close();
        System.out.println("ventoy.img ready for external verification");
        System.out.println("ALL TEST2 DONE");
    }
}
