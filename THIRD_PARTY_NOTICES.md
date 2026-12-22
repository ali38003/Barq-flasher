# Existing third-party components

No new runtime dependency is required by the flash integrity changes.

- Apache Commons Compress 1.21, Apache License 2.0, https://commons.apache.org/proper/commons-compress/
- XZ for Java, see the upstream license for the selected version, https://tukaani.org/xz/java.html
- The existing multi-boot integration expects Ventoy 1.1.19 boot files, GPL-3.0. See assets/ventoy/NOTICE.txt. These assets are absent from the source tree and need a separate licensing decision before distribution.

The WIM splitter is implemented in Java without linking Rufus or wimlib. The binary sample and test tooling used to check Windows compatibility are not included.

The NTFS layouts were generated offline with MIT-licensed DiscUtils 0.16.13. See tools/NTFS_TEMPLATES.md and assets/ntfs/NOTICE.txt. No DiscUtils binary or Microsoft DBX asset is packaged.
