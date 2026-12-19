package com.ali.flasher;

public interface Progress {
    /** phase: short machine key; done/total in bytes (total may be -1 unknown). */
    void onProgress(String phase, long done, long total);
    boolean isCancelled();
}
