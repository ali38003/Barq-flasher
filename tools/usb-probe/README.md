# Standalone Android USB probe

Close other applications using the drive first. Connect one USB mass storage device, grant temporary USB access and tap the scan button. The probe requests exclusive interface access, which may temporarily interrupt Android file access. It limits SCSI operations to inquiry, readiness, sense, capacity and sector reads. It displays transport status without file data or serial numbers. It has no network permission.

Build Probe.java separately using the manifest here, the repository src as the Java source path, Android API 34 and minSdk 26. Keep this activity outside the main flasher build. See ../usb-test/README.md for simulated checks.
