# Read-only USB integration tests

Run from the repository root with JDK 17. The compiler resolves the USB stubs only for this test. Keep this tree out of Android build inputs.

PowerShell

```powershell
javac --release 8 -encoding UTF-8 -sourcepath 'src;tools/usb-test' -d build/usb-test tools/usb-test/UsbOpenTest.java
if ($LASTEXITCODE -eq 0) { java -cp build/usb-test UsbOpenTest }
```

Linux and macOS

```sh
javac --release 8 -encoding UTF-8 -sourcepath src:tools/usb-test -d build/usb-test tools/usb-test/UsbOpenTest.java &&
java -cp build/usb-test UsbOpenTest
```

The scripted target exercises the real UsbMassStorage.open and read methods. It rejects write commands, unexpected transfers, and incomplete BOT handshakes. Scenarios cover fixed and descriptor sense, readiness, missing media, unsupported TEST UNIT READY, a failed fallback sector read, an invalid CSW tag, and a reader with an empty first slot. These tests do not exercise a real phone, OTG adapter or drive.

Capacity cases include a recoverable IN stall, a missing command status wrapper and a short response with a misleading success status.
