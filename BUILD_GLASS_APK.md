# Build Glass Gallery APK

The GitHub Actions workflow `.github/workflows/build-glass-gallery.yml` builds the Foss debug APK with:

```bash
./gradlew --no-daemon :app:assembleFossDebug
```

The APK is uploaded as the `Gallery-Glass-Debug-APK` workflow artifact when the build succeeds.

## AI Enhance

The first AI Enhance run downloads the compact Real-ESRGAN ONNX model. After that one-time download, enhancement runs locally on the device. The current implementation caps the input image's longest edge at 1024 pixels to manage memory use. This is a super-resolution/noise-reduction feature, not dedicated face restoration.

## Verification status

A successful CI build and device installation must be confirmed before treating the APK as release-ready.
