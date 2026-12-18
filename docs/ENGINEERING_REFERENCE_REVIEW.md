# Camera and Image Pipeline Reference Review

This document records the engineering lessons used to guide SteadyCam Pro. The aim is to adopt proven API patterns and compatible algorithms, not to indiscriminately copy whole applications.

## Current implementation in this review

### AMD FidelityFX CAS
- Integrated the sharpen-only, no-upscale CAS kernel into the existing OpenGL ES 3.0 camera fragment shader.
- Uses the five-sample axial no-scaling neighbourhood, contrast-adaptive negative-lobe weight, and sRGB/linear conversion around the filter.
- Uses the existing Sharpness control and the performance/thermal gate.
- Attribution and MIT notice: `THIRD_PARTY_NOTICES.md`.
- Upstream: https://github.com/GPUOpen-Effects/FidelityFX-CAS

## Capture architecture and capability checks

### Android Camera Samples
Use the official samples as the canonical implementation reference for:
- Camera2 constrained high-speed capture sessions. A high-speed capability reported by the camera is not equivalent to a normal CameraX preview stream at that rate.
- CameraX video stabilization capability queries, including preview stabilization and recorded-video stabilization.
- CameraX feature-combination checks for combinations such as 60 FPS, stabilization, and HDR.
- RAW capture, DNG creation, sensor pixel modes, and maximum-resolution image output.
- CameraX extensions and dynamic-range profiles.

High-speed reference:
https://github.com/android/camera-samples/tree/main/samples/camera2-slowmotion

Stabilization reference:
https://github.com/android/camera-samples/tree/main/samples/camerax-videostabilization

Feature-combination reference:
https://github.com/android/camera-samples/tree/main/samples/camerax-featurecombination

RAW reference:
https://github.com/android/camera-samples/tree/main/samples/camera2-rawcapture

### LineageOS Aperture
Use Aperture for practical camera UI and CameraX extension / video stabilization mode behaviour. It checks the actual supported stabilization modes and prefers preview stabilization where available, instead of assuming support from a generic device flag.
https://github.com/LineageOS/android_packages_apps_Aperture

### Google Grafika
Use Grafika as a reference for EGL surfaces, SurfaceTexture input, MediaCodec input surfaces, encoder draining, frame timestamps, and avoiding producer back-pressure. It is an older test app, so individual patterns must still be checked against current Android APIs.
https://github.com/google/grafika

## Stabilization

### Gyroflow
Use its engineering concepts as a design reference:
- Integrate motion using actual sensor/frame timestamps.
- Work with orientation/quaternion trajectories, not independent per-frame angle guesses.
- Smooth the virtual camera path with a tunable model.
- Treat crop/FOV as a first-class constraint; smoothing and horizon locking require more crop.
- Account for lens distortion and rolling-shutter readout when the sensor/metadata allow it.

Gyroflow is GPL-3.0. No Gyroflow source is copied into SteadyCam Pro; any implementation here must be independently written or separately licensed.
https://github.com/gyroflow/gyroflow

## Still-photo computational photography

### HDR+
HDR+ is a burst pipeline: RAW frames, alignment, merging, and reconstruction. It is not equivalent to applying a denoise shader to a single JPEG. A realistic future implementation requires Camera2 RAW/burst capture, frame-to-frame motion rejection/alignment, and a native processing pipeline.
https://github.com/timothybrooks/hdr-plus

### Real-ESRGAN, NAFNet, and SwinIR
These are candidates for optional, offline restoration:
- Real-ESRGAN: practical super-resolution / restoration.
- NAFNet: image restoration and denoising.
- SwinIR: restoration, denoising, and super-resolution.

Do not run these models on every preview frame. Their latency, memory use, and model-weight licensing must be assessed separately. Model inference must never replace or overwrite the untouched original capture. Store enhanced output as a separate derivative and make clear that generative restoration can invent texture rather than recover sensor detail.

Upstream:
- https://github.com/xinntao/Real-ESRGAN-ncnn-vulkan
- https://github.com/megvii-research/NAFNet
- https://github.com/JingyunLiang/SwinIR

## Scaling and sharpening

### FidelityFX FSR
FSR is designed for spatial upscaling from a lower-resolution render. It can improve the appearance of an image when scaling is required, but it cannot recreate optical detail missing from a low-resolution camera stream. It should not be used to label a lower-resolution capture as native 4K.
https://github.com/GPUOpen-Effects/FidelityFX-FSR

## Open Camera
Open Camera provides useful feature references for HDR alignment/ghost removal, noise reduction, exposure bracketing, Camera2 controls, RAW, and histogram/focus aids. It is GPL-3.0-or-later, so SteadyCam Pro treats it as a behavioural reference only and does not copy its source.
https://opencamera.sourceforge.io/

## Recommended engineering sequence

1. Verify the native camera stream size, frame duration, negotiated CameraX output, encoder size, and actual encoded frame rate on-device. Keep 4K30, 4K60, 1080p60, and constrained high-speed modes as separate capability combinations.
2. Add manufacturer CameraX HDR/Night extensions only when the active camera reports support. Preserve a plain capture fallback.
3. Improve stabilization with timestamped orientation/quaternion integration and calibrated camera orientation. Add dynamic crop with explicit maximum crop limits.
4. Add a RAW/DNG and multi-frame capture path before attempting HDR+ style burst fusion.
5. Add optional offline restoration models one at a time. Preserve originals, profile memory use, and verify model-weight licences.
6. Tune image quality against original-camera reference photos and chart-based tests. Do not equate sharpening strength with true resolved detail.
