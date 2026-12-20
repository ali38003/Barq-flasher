# Android flash safety

Goal: reject invalid input before writes, verify extracted data and preserve the existing appearance.

- Explorer implemented split-set header validation. Verification work added FAT32 and exFAT readback. QA covered RAW, archives and multi-boot planning. Integration added device and source checks, ISO extent handling, SWM generation and regression tests.
- Completed local JVM and Android API 34 source compilation checks. The Android compile used a local resource constant for the missing notification icon. Six simulated suites also passed on SM-A165F using the personal test build. Test and Test2 used file-backed media locally.
- Tested a small WIM against Windows WIMSplitFile. All three parts matched except the generated group ID. Windows loaded the image with references. A synthetic 6 GiB plan covers 64-bit arithmetic.
- Branch is based on the public 1.5.3 sources. The private 1.6.12 test artifact retains the newer app UI and resources. The branch cannot recreate that newer interface without its source.
- Next Exact Action: verify the merged changes on expendable media and UEFI hardware before a release. See docs/EXTERNAL_SETUP_CHECKLIST.md. No real USB media were changed.

2026-12-20T21:23:43.5068853Z | 1.6.14: GPT consistency and mirror checks, protected custom Ventoy configuration, validated WIM ranges, fixed TAR extraction and restored missing archive dependencies. Seven suites passed on Android with simulated devices. UI instruction comparison unchanged. Next Exact Action: hardware UEFI boot tests on disposable media.
[2026-12-20T21:39:33.7646289Z] 1.6.15 test. Explorer implemented optical UDF and deterministic NTFS layouts, QA covered NTFS reader and dual-volume tests, verification added PE/Authenticode checks. Integrated Windows EFI + NTFS path and restore formatting. Local image tests and twelve Android suites passed. 4295032835-byte test payload independently reopened on host. No revocation data included. Next Exact Action is physical Windows Setup validation on expendable media before release.
