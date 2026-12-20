# Release checks

- [ ] Obtain the matching Android sources, icons and release signing key in a secure local environment before publishing an update. A test key cannot replace another signature.
- [ ] Before redistribution review existing boot-asset licensing in assets/ventoy/NOTICE.txt. No Ventoy binaries are included in this branch.
- [ ] On expendable USB media test interruption, drive substitution, cancellation and readback on 512-byte and 4096-byte devices where supported.
- [ ] Boot the generated Linux and Windows media in the intended firmware modes. Verify Windows Setup can read a full multi-part install image and proceed through a trial install on a disposable disk.
- [ ] Compare the Arabic and English screens and themes to the matching release on hardware.

No cloud service, payment, API token or external server is needed. Local build paths are in .env.example.
