package com.ali.flasher;

import java.io.IOException;
import java.util.List;
import java.util.Locale;

/** Offline assessment of visible EFI files. Firmware keys and policy are not consulted. */
final class BootReport {
    int checked, valid, unsigned, unknown, failed;
    String problem = "";
    static BootReport scan(Iso9660.Source src,List<Iso9660.Entry> entries) {
        BootInspector inspector = new BootInspector();
        BootReport r = new BootReport();
        long budget = 128L << 20;
        for (Iso9660.Entry e : entries) {
            String path = e.path.toLowerCase(Locale.ROOT);
            if(e.dir || !path.endsWith(".efi") ||
                    !(path.startsWith("efi/") || path.equals("bootmgr.efi"))) continue;
            if(r.checked++ >= 128 || e.size > budget) {r.unknown++; continue;}
            budget -= e.size;
            try {
                BootInspector.Result result = inspector.inspect(src,e);
                if(result.signatureValid)r.valid++;
                else if(!result.signaturePresent)r.unsigned++;
                else if(result.signatureDetail.contains("mismatch") ||
                        "Invalid RSA signature".equals(result.signatureDetail)) {
                    r.failed++;
                    if(r.problem.isEmpty())r.problem=e.path;
                } else r.unknown++;
            } catch (IOException | IllegalArgumentException ex) {
                r.unknown++;
            }
        }
        return r;
    }
    String text(boolean ar) {
        if(checked==0)return ar?"لم يُعثر على ملفات إقلاع EFI ظاهرة.":"No exposed EFI loaders found.";
        return (ar?"فحص EFI المحلي • توقيع مطابق ":"Local EFI check • verified ")+valid+
                (ar?"، بلا توقيع ":", unsigned ")+unsigned+
                (ar?"، تعذّر التحقق ":", inconclusive ")+unknown+
                (ar?"، فشل التوقيع ":", failed ")+failed+
                (problem.isEmpty()?"":" ("+problem+")")+
                (ar?". لم تُفحص ثقة الجهاز أو قوائم الإلغاء.":". Device trust and revocation were not checked.");
    }
}
